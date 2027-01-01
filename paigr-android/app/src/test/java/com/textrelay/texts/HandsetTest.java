package com.textrelay.texts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.textrelay.calls.Connection;
import com.textrelay.calls.TestClock;
import com.textrelay.calls.Wire;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** This phone's side of a call, with a relay phone and a connection the test plays. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class HandsetTest {
    private final TestClock clock = new TestClock();
    private final FakeAir air = new FakeAir();
    private final List<Handset.State> states = new ArrayList<>();
    private final Handset phone = new Handset(clock, air, () -> 1_000_000 + clock.now(), states::add);
    private static final String A = "a".repeat(32), B = "b".repeat(32);

    static final class FakeConnection implements Connection {
        final String id;
        final Events events;
        final List<JSONObject> said = new ArrayList<>();
        boolean open, sound, muted, closed;
        int offers, rounds;
        String answered = "";
        final List<JSONArray> ways = new ArrayList<>();

        FakeConnection(String id, Events events) {
            this.id = id;
            this.events = events;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public State state() {
            return open ? State.CONNECTED : State.CONNECTING;
        }

        @Override
        public boolean isOpen() {
            return open && !closed;
        }

        @Override
        public void offer() {
            offers++;
            events.onLocal(this, "offer", offers, "sdp " + offers);
        }

        @Override
        public void restart() {
            rounds++;
            offer();
        }

        @Override
        public void accept(int round, String sdp) {
            throw new AssertionError("a device never answers");
        }

        @Override
        public void answered(int round, String sdp) {
            answered = round + " " + sdp;
        }

        @Override
        public void candidates(int round, JSONArray list) {
            ways.add(list);
        }

        @Override
        public void setSound(boolean on) {
            sound = on;
        }

        @Override
        public void setMuted(boolean on) {
            muted = on;
        }

        @Override
        public boolean send(JSONObject m) {
            if (!isOpen()) return false;
            said.add(m);
            return true;
        }

        @Override
        public void stats(Consumer<JSONObject> then) {
        }

        @Override
        public void close() {
            closed = true;
        }

        void opens() {
            open = true;
            events.onState(this, State.CONNECTED);
            events.onOpen(this);
        }

        void says(Object... pairs) {
            events.onMessage(this, Wire.obj(pairs));
        }

        /** The relay phone closed its end. */
        void leaves() {
            open = false;
            events.onClosed(this);
        }

        /** The relay phone's calls, each { id, state, ... }. */
        void calls(JSONObject... calls) {
            JSONArray a = new JSONArray();
            for (JSONObject c : calls) a.put(c);
            says("t", "state", "calls", a, "sound", "ok", "heard", true);
        }

        String words() {
            StringBuilder b = new StringBuilder();
            for (JSONObject o : said) b.append(b.length() > 0 ? ", " : "").append(o.optString("t")).append(o.has("id") ? " " + o.optString("id").charAt(0) : "");
            return b.toString();
        }
    }

    final class FakeAir implements Handset.Air {
        final List<JSONObject> said = new ArrayList<>();
        final List<FakeConnection> made = new ArrayList<>();
        String refuse;

        @Override
        public void say(String call, JSONObject words) {
            said.add(words);
        }

        @Override
        public void connection(String leg, Connection.Events events, BiConsumer<Connection, String> then) {
            clock.execute(() -> {
                if (refuse != null) {
                    then.accept(null, refuse);
                    return;
                }
                FakeConnection c = new FakeConnection(leg, events);
                made.add(c);
                then.accept(c, null);
            });
            clock.run();
        }

        FakeConnection leg() {
            return made.get(made.size() - 1);
        }

        JSONObject last() {
            return said.get(said.size() - 1);
        }
    }

    private Handset.State now() {
        return phone.state();
    }

    /** Why the last call that ended did. */
    private String lastEnd() {
        for (int i = states.size() - 1; i >= 0; i--) if (states.get(i).phase == Handset.Phase.ENDED) return states.get(i).why;
        return null;
    }

    private void rings(String call) {
        phone.heardFromRelay(call, Wire.obj("t", "ring", "num", "+15555550100", "name", "Ann", "conv", "ann", "sim", 1, "ts", System.currentTimeMillis()));
        clock.run();
    }

    private static JSONObject line(String id, String state, String num, String name) {
        return Wire.obj("id", id, "state", state, "num", num, "name", name, "secs", "active".equals(state) ? 3 : null);
    }

    @Test
    public void aCallRingsConnectsAndIsAnsweredAtOnce() {
        rings(A);
        assertEquals(Handset.Phase.RINGING, now().phase);
        assertEquals("Ann", now().name);
        JSONObject offer = air.last();
        assertEquals("ring", offer.optString("for"));
        assertFalse("nothing of who it is goes back", offer.has("num") || offer.has("conv"));
        FakeConnection c = air.leg();
        phone.heardFromRelay(A, Wire.obj("t", "answer", "leg", c.id, "i", 1, "sdp", "x"));
        assertEquals("1 x", c.answered);
        c.opens();
        assertFalse("ringing leaves the microphone and the speaker alone", c.sound);
        phone.answer();
        assertTrue(c.sound);
        assertEquals("take a", c.words());
        phone.heardFromRelay(A, Wire.obj("t", "stop", "why", "answered", "leg", c.id));
        assertTrue("that was this phone", now().busy());
        c.calls(line(A, "active", "+15555550100", "Ann"));
        assertEquals(Handset.Phase.TALKING, now().phase);
        assertEquals(997_000 + clock.now(), now().since);
        phone.hangUp();
        assertEquals("take a, hang", c.words());
        assertFalse(now().busy());
        c.says("t", "gone", "why", "over");
        assertTrue(c.closed);
        clock.advance(Handset.OVER_MS + 1);
        assertEquals(Handset.Phase.IDLE, now().phase);
    }

    @Test
    public void answeredBeforeTheConnectionIsThere() {
        rings(A);
        phone.answer();
        assertEquals(Handset.Phase.ANSWERING, now().phase);
        FakeConnection c = air.leg();
        assertEquals("", c.words());
        c.opens();
        assertTrue(c.sound);
        assertEquals("take a", c.words());
    }

    @Test
    public void anotherDeviceAnswersOrThePhoneItselfOrNobody() {
        for (String[] w : new String[][] { { "answered", "elsewhere" }, { "home", "home" }, { "missed", "missed" }, { "declined", "declined" } }) {
            String call = Wire.newCall();
            rings(call);
            FakeConnection c = air.leg();
            phone.heardFromRelay(call, Wire.obj("t", "stop", "why", w[0], "leg", "f".repeat(16)));
            assertEquals(w[1], now().why);
            assertTrue(c.closed);
            rings(call);
            assertEquals("a late ring for it starts nothing", Handset.Phase.ENDED, now().phase);
            clock.advance(Handset.OVER_MS + 1);
        }
    }

    @Test
    public void decliningWorksWithAndWithoutAConnection() {
        rings(A);
        phone.decline();
        assertEquals("decline", air.last().optString("t"));
        assertEquals("declined", now().why);
        clock.advance(Handset.OVER_MS + 1);
        rings(B);
        air.leg().opens();
        phone.decline();
        assertEquals("decline b", air.leg().words());
        assertEquals("the connection closes at once, so through the inbox as well", "decline", air.last().optString("t"));
    }

    @Test
    public void aRingFromLongAgoIsNone() {
        phone.heardFromRelay(A, Wire.obj("t", "ring", "num", "1", "ts", System.currentTimeMillis() - 11 * 60_000L));
        assertEquals(Handset.Phase.IDLE, now().phase);
    }

    @Test
    public void whileItRingsAConnectionThatDoesntComeIsTriedAgain() {
        rings(A);
        FakeConnection first = air.leg();
        clock.advance(Handset.AGAIN_MS + 1);
        assertTrue(first.closed);
        FakeConnection second = air.leg();
        assertNotEquals(first, second);
        second.opens();
        clock.advance(Handset.AGAIN_MS * 3);
        assertEquals("connected now, and left alone", second, air.leg());
        clock.advance(Handset.RING_MS);
        assertEquals("nobody rings for ever", "missed", lastEnd());
    }

    @Test
    public void aCallOfItsOwn() {
        assertTrue(phone.dial(A, "8015550123", "Bo", "", 2));
        clock.run();
        assertEquals(Handset.Phase.STARTING, now().phase);
        JSONObject offer = air.last();
        assertEquals("dial", offer.optString("for"));
        assertEquals("8015550123", offer.optString("num"));
        assertEquals(2, offer.optInt("sim"));
        assertFalse("one call at a time", phone.dial(B, "1", "", "", 0));
        FakeConnection c = air.leg();
        phone.heardFromRelay(A, Wire.obj("t", "answer", "leg", c.id, "i", 1, "sdp", "x"));
        c.opens();
        assertTrue("its caller hears the line from the first ring", c.sound);
        c.calls(line(A, "dialing", "8015550123", ""));
        assertEquals(Handset.Phase.CALLING, now().phase);
        assertEquals("the name this phone knew", "Bo", now().name);
        c.calls(line(A, "active", "8015550123", ""));
        assertEquals(Handset.Phase.TALKING, now().phase);
        c.says("t", "gone", "why", "over");
        assertEquals("over", now().why);
    }

    @Test
    public void aConversationIsCalledByItsIdAlone() {
        phone.dial(A, "", "Ann", "ann", 0);
        clock.run();
        assertEquals("ann", air.last().optString("conv"));
        assertFalse(air.last().has("num"));
    }

    @Test
    public void whyACallDidntHappen() {
        for (String[] w : new String[][] { { "emergency", "emergency" }, { "busy", "line" }, { "off", "off" }, { "number", "number" } }) {
            phone.dial(Wire.newCall(), "911", "", "", 0);
            clock.run();
            FakeConnection c = air.leg();
            phone.heardFromRelay(now().call, Wire.obj("t", "no", "leg", c.id, "why", w[0]));
            assertEquals(w[1], now().why);
            clock.advance(Handset.OVER_MS + 1);
        }
        // nobody answers at the relay phone
        phone.dial(A, "1", "", "", 0);
        clock.advance(Handset.ANSWER_MS + 1);
        assertEquals("unreachable", now().why);
        clock.advance(Handset.OVER_MS + 1);
        // it answers, and the two never get through to each other
        phone.dial(B, "1", "", "", 0);
        clock.run();
        phone.heardFromRelay(B, Wire.obj("t", "answer", "leg", air.leg().id, "i", 1, "sdp", "x"));
        clock.advance(Handset.ANSWER_MS + 1);
        assertTrue(now().busy());
        clock.advance(Handset.CONNECT_MS);
        assertEquals("unreachable", lastEnd());
        // the inbox's own no
        air.refuse = "minutes";
        phone.dial(Wire.newCall(), "1", "", "", 0);
        clock.run();
        assertEquals("minutes", now().why);
    }

    @Test
    public void theOtherSideWasBusy() {
        phone.dial(A, "1", "", "", 0);
        clock.run();
        FakeConnection c = air.leg();
        c.opens();
        c.calls(Wire.obj("id", A, "state", "ended", "why", "busy"));
        c.says("t", "gone", "why", "over");
        assertEquals("busy", now().why);
    }

    @Test
    public void aConnectionThatDropsIsTriedAgainAndThenGivenUp() {
        phone.dial(A, "1", "", "", 0);
        clock.run();
        FakeConnection c = air.leg();
        c.opens();
        c.calls(line(A, "active", "1", ""));
        c.events.onState(c, Connection.State.SHAKY);
        assertEquals("shaky", now().link);
        assertEquals(0, c.rounds);
        clock.advance(Handset.SHAKY_MS + 1);
        assertEquals(1, c.rounds);
        clock.advance(Handset.ROUND_MS);
        assertEquals(2, c.rounds);
        c.events.onState(c, Connection.State.CONNECTED);
        assertEquals("ok", now().link);
        clock.advance(Handset.LOST_MS * 2);
        assertEquals("back, and no more rounds", 2, c.rounds);
        assertTrue(now().busy());
        c.events.onState(c, Connection.State.LOST);
        clock.advance(Handset.LOST_MS + 1);
        assertEquals("lost", now().why);
        assertTrue(c.closed);
        assertEquals("the relay phone isn't left waiting", "bye", air.last().optString("t"));
        assertEquals(c.id, air.last().optString("leg"));
    }

    @Test
    public void hungUpWithNoWordBack() {
        phone.dial(A, "1", "", "", 0);
        clock.run();
        FakeConnection c = air.leg();
        c.opens();
        c.calls(line(A, "active", "1", ""));
        int before = air.said.size();
        phone.hangUp();
        clock.advance(Handset.HANGUP_MS - 100);
        assertEquals("the connection is fine: that's enough", before, air.said.size());
        assertFalse(c.closed);
        clock.advance(200);
        assertEquals("bye", air.last().optString("t"));
        assertEquals(c.id, air.last().optString("leg"));
        assertTrue(c.closed);
        assertEquals("over", lastEnd());
    }

    @Test
    public void theRelayPhoneClosesWithoutAWord() {
        phone.dial(A, "1", "", "", 0);
        clock.run();
        FakeConnection c = air.leg();
        c.opens();
        c.calls(line(A, "active", "1", ""));
        c.leaves();
        assertTrue("its word for why may still come", now().busy());
        clock.advance(Handset.CLOSED_MS + 1);
        assertEquals("asked", 1, c.rounds);
        phone.heardFromRelay(A, Wire.obj("t", "no", "leg", c.id, "why", "over"));
        assertEquals("over", now().why);
        assertFalse(now().busy());
        clock.advance(Handset.OVER_MS + 1);

        phone.dial(B, "1", "", "", 0);
        clock.run();
        c = air.leg();
        c.opens();
        c.calls(line(B, "active", "1", ""));
        phone.hangUp();
        int before = air.said.size();
        c.leaves();
        assertTrue("hung up, and it closed: that's the word back", c.closed);
        clock.advance(Handset.HANGUP_MS * 2);
        assertEquals(before, air.said.size());
    }

    @Test
    public void anotherNetworkIsFoundAtOnce() {
        phone.networkChanged();
        rings(A);
        phone.networkChanged();
        assertEquals("not before there's a connection to move", 0, air.leg().rounds);
        air.leg().opens();
        phone.networkChanged();
        assertEquals(1, air.leg().rounds);
    }

    @Test
    public void aSecondCallOnHoldSwappedMergedAndEnded() {
        rings(A);
        FakeConnection c = air.leg();
        c.opens();
        phone.answer();
        c.calls(line(A, "active", "+15555550100", "Ann"), line(B, "ringing", "8015550123", "Bo"));
        assertEquals("Ann", now().name);
        assertEquals("Bo", now().waiting.name);
        phone.answerSecond();
        c.calls(line(A, "held", "+15555550100", "Ann"), line(B, "active", "8015550123", "Bo"));
        assertNull(now().waiting);
        assertEquals("Bo", now().name);
        assertEquals("Ann", now().held.name);
        phone.swap();
        phone.hold(true);
        phone.merge();
        phone.keys("1#");
        assertEquals("take a, take b, hold a, hold b, merge, tone", c.words());
        String both = "c".repeat(32);
        c.calls(line(A, "joined", "+15555550100", "Ann"), line(B, "joined", "8015550123", "Bo"), line(both, "active", "", "Conference call"));
        assertEquals(2, now().people.size());
        assertEquals("Conference call", now().name);
        assertEquals("the first one's number isn't the conference's", "", now().num);
        phone.add(Wire.newCall(), "1", "", 0);
        c.says("t", "cant", "why", "busy");
        assertEquals("busy", now().cant);
        assertEquals(1, now().note);
        phone.mute(true);
        assertTrue(c.muted);
        assertTrue(now().muted);
    }

    @Test
    public void aRingWhileTalkingIsLeftToTheRelayPhoneToTell() {
        rings(A);
        air.leg().opens();
        phone.answer();
        rings(B);
        assertEquals(A, now().call);
        assertEquals(1, air.made.size());
    }

    @Test
    public void aCallThatCameMeanwhileRingsOnceThisOneIsOver() {
        // its ring got here before the word that the first was over
        rings(A);
        FakeConnection c = air.leg();
        c.opens();
        phone.answer();
        c.calls(line(A, "active", "+15555550100", "Ann"));
        rings(B);
        c.says("t", "gone", "why", "over");
        assertEquals(Handset.Phase.ENDED, now().phase);
        assertTrue(c.closed);
        clock.advance(401);
        assertEquals(Handset.Phase.RINGING, now().phase);
        assertEquals(B, now().call);
        assertEquals(2, air.made.size());

        // one that stopped ringing meanwhile doesn't
        phone.answer();
        air.leg().opens();
        air.leg().calls(line(B, "active", "+15555550100", "Ann"));
        String third = "c".repeat(32);
        rings(third);
        phone.heardFromRelay(third, Wire.obj("t", "stop", "why", "missed"));
        air.leg().says("t", "gone", "why", "over");
        clock.advance(Handset.OVER_MS + 1);
        assertEquals(Handset.Phase.IDLE, now().phase);
    }

    @Test
    public void hungUpAndCalledAgainAtOnce() {
        phone.dial(A, "1", "", "", 0);
        clock.run();
        FakeConnection first = air.leg();
        first.opens();
        first.calls(line(A, "active", "1", ""));
        phone.hangUp();
        assertFalse(first.closed);
        assertTrue(phone.dial(B, "1", "", "", 0));
        clock.run();
        FakeConnection second = air.leg();
        first.says("t", "gone", "why", "over");   // the last word about the first is no word about the second
        assertEquals(Handset.Phase.STARTING, now().phase);
        clock.advance(1_000);
        assertTrue("closed once it had time for its last words", first.closed);
        second.opens();
        second.calls(line(B, "dialing", "1", ""));
        assertEquals(Handset.Phase.CALLING, now().phase);
    }

    @Test
    public void hungUpOverAConnectionThatStruggles() {
        rings(A);
        FakeConnection c = air.leg();
        c.opens();
        phone.answer();
        c.calls(line(A, "active", "+15555550100", "Ann"));
        c.events.onState(c, Connection.State.SHAKY);
        phone.hangUp();
        assertEquals("take a, hang", c.words());
        assertEquals("through the inbox too", "bye", air.last().optString("t"));
        assertEquals(c.id, air.last().optString("leg"));
    }

    @Test
    public void theRelayPhonesLastWordThroughTheInbox() {
        rings(A);
        FakeConnection c = air.leg();
        c.opens();
        phone.answer();
        c.calls(line(A, "active", "+15555550100", "Ann"));
        c.events.onState(c, Connection.State.SHAKY);
        phone.heardFromRelay(A, Wire.obj("t", "no", "leg", c.id, "why", "over"));
        assertEquals("over", now().why);
        assertTrue(c.closed);

        rings(B);
        phone.heardFromRelay(B, Wire.obj("t", "no", "leg", air.leg().id, "why", "answered"));
        assertEquals("elsewhere", now().why);
    }
}
