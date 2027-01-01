package com.textrelay.relay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.textrelay.calls.Connection;
import com.textrelay.calls.TestClock;
import com.textrelay.calls.Wire;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** The relay phone's call logic, with a line, a sound and devices the test plays. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class SwitchboardTest {
    private final TestClock clock = new TestClock();
    private final FakeLine line = new FakeLine();
    private final FakeSound sound = new FakeSound();
    private final FakeAir air = new FakeAir();
    private final Switchboard board = new Switchboard(clock, line, sound, air);
    private static final String A = "a".repeat(32), B = "b".repeat(32);
    private static final String PHONE = "1".repeat(16), FLIP = "2".repeat(16), THIRD = "3".repeat(16);

    static final class FakeLine implements Switchboard.Line {
        final List<String> did = new ArrayList<>();
        String no;

        @Override
        public void answer(String call) {
            did.add("answer " + call.charAt(0));
        }

        @Override
        public void decline(String call) {
            did.add("decline " + call.charAt(0));
        }

        @Override
        public void hangUp(String call) {
            did.add("hangup " + call.charAt(0));
        }

        @Override
        public void hold(String call, boolean on) {
            did.add((on ? "hold " : "unhold ") + call.charAt(0));
        }

        @Override
        public void tone(String call, char key) {
            did.add("tone " + call.charAt(0) + key);
        }

        @Override
        public void merge(String call) {
            did.add("merge " + call.charAt(0));
        }

        @Override
        public String place(String call, String number, int sim) {
            did.add("place " + number + (sim > 0 ? " sim " + sim : ""));
            return no;
        }

        @Override
        public boolean emergency(String number) {
            return number.equals("911");
        }
    }

    static final class FakeSound implements Switchboard.Sound {
        boolean open, live;
        int opened, retries;

        @Override
        public void open() {
            if (!open) opened++;
            open = true;
        }

        @Override
        public void close() {
            open = false;
        }

        @Override
        public void live(boolean on) {
            live = on;
        }

        @Override
        public void retry() {
            retries++;
        }

        @Override
        public String state() {
            return open ? "ok" : "";
        }

        @Override
        public boolean heard() {
            return false;
        }
    }

    final class FakeAir implements Switchboard.Air {
        final List<JSONObject> said = new ArrayList<>();
        final List<JSONObject> log = new ArrayList<>();
        final Map<String, FakeConnection> legs = new HashMap<>();
        /** Connections are made at once, or wait until the test says so. */
        boolean slow, none;
        final List<Runnable> waiting = new ArrayList<>();
        int rings;

        @Override
        public void say(String call, JSONObject signal, boolean ring) {
            try {
                said.add(new JSONObject(signal.toString()).put("call", call));
            } catch (org.json.JSONException e) {
                throw new AssertionError(e);
            }
            if (ring) rings++;
        }

        @Override
        public void connection(String leg, Connection.Events events, Consumer<Connection> then) {
            Runnable r = () -> {
                FakeConnection c = new FakeConnection(leg, events);
                legs.put(leg, c);
                then.accept(none ? null : c);
            };
            if (slow) waiting.add(r);
            else r.run();
        }

        @Override
        public void finished(String call, JSONObject entry) {
            log.add(entry);
        }

        @Override
        public String numberOf(String conversation) {
            return "ann".equals(conversation) ? "+1 (555) 010-0100" : null;
        }

        @Override
        public JSONObject who(String number) {
            return number.endsWith("5550100") ? Wire.obj("name", "Ann", "conv", "ann") : new JSONObject();
        }

        JSONObject last(String t) {
            for (int i = said.size() - 1; i >= 0; i--) if (t.equals(said.get(i).optString("t"))) return said.get(i);
            return null;
        }
    }

    static final class FakeConnection implements Connection {
        final String id;
        final Events events;
        final List<JSONObject> got = new ArrayList<>();
        State state = State.CONNECTING;
        boolean open, sound, closed;
        int round;
        final List<String> ways = new ArrayList<>();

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
            return state;
        }

        @Override
        public boolean isOpen() {
            return open && !closed;
        }

        @Override
        public void offer() {
        }

        @Override
        public void restart() {
        }

        @Override
        public void accept(int round, String sdp) {
            this.round = round;
            events.onLocal(this, "answer", round, "answer to " + sdp);
        }

        @Override
        public void answered(int round, String sdp) {
        }

        @Override
        public void candidates(int round, JSONArray list) {
            for (int i = 0; i < list.length(); i++) ways.add(list.optJSONObject(i).optString("c"));
        }

        @Override
        public void setSound(boolean on) {
            sound = on;
        }

        @Override
        public void setMuted(boolean muted) {
        }

        @Override
        public boolean send(JSONObject message) {
            if (closed) return false;
            try {
                got.add(new JSONObject(message.toString()));
            } catch (org.json.JSONException e) {
                throw new AssertionError(e);
            }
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
            state = State.CONNECTED;
            events.onState(this, state);
            events.onOpen(this);
        }

        void state(State s) {
            state = s;
            events.onState(this, s);
        }

        void says(Object... pairs) {
            events.onMessage(this, Wire.obj(pairs));
        }

        /** The device closed its end. */
        void leaves() {
            open = false;
            events.onClosed(this);
        }

        JSONObject last(String t) {
            for (int i = got.size() - 1; i >= 0; i--) if (t.equals(got.get(i).optString("t"))) return got.get(i);
            return null;
        }

        JSONObject call(int i) {
            return last("state").optJSONArray("calls").optJSONObject(i);
        }
    }

    @Before
    public void on() {
        board.setOn(true);
    }

    private FakeConnection offer(String call, String leg, Object... more) {
        Object[] p = new Object[8 + more.length];
        System.arraycopy(new Object[] { "t", "offer", "leg", leg, "i", 1, "sdp", "o" }, 0, p, 0, 8);
        System.arraycopy(more, 0, p, 8, more.length);
        board.heard(call, Wire.obj(p));
        return air.legs.get(leg);
    }

    private void rings(String id) {
        board.line(id, "ringing", false, "+15555550100", "", 1);
    }

    @Test
    public void theFirstDeviceToAnswerHasTheCall() {
        rings(A);
        JSONObject ring = air.last("ring");
        assertEquals("Ann", ring.optString("name"));
        assertEquals("ann", ring.optString("conv"));
        assertEquals("+15555550100", ring.optString("num"));
        assertEquals(1, air.rings);

        FakeConnection phone = offer(A, PHONE, "for", "ring"), flip = offer(A, FLIP, "for", "ring");
        assertEquals("answer to o", air.last("answer").optString("sdp"));
        phone.opens();
        flip.opens();
        assertEquals("ringing", phone.call(0).optString("state"));
        assertFalse("nothing is heard while it rings", phone.sound || flip.sound);
        assertTrue("the SIM's call isn't touched while it rings", line.did.isEmpty());

        flip.says("t", "take");
        assertEquals("[answer a]", line.did.toString());
        assertTrue(flip.sound);
        assertFalse(phone.sound);
        assertEquals("answered", phone.last("gone").optString("why"));
        JSONObject stop = air.last("stop");
        assertEquals("answered", stop.optString("why"));
        assertEquals(FLIP, stop.optString("leg"));
        clock.advance(1000);
        assertTrue(phone.closed);
        assertFalse(flip.closed);

        phone.says("t", "take");   // too late
        assertEquals("[answer a]", line.did.toString());

        board.line(A, "active", false, "+15555550100", "", 1);
        assertTrue(sound.open);
        assertEquals("active", flip.call(0).optString("state"));

        flip.says("t", "tone", "d", "12#x");
        flip.says("t", "hang");
        assertEquals("[answer a, tone a1, tone a2, tone a#, hangup a]", line.did.toString());
        board.over(A, "local");
        assertEquals("ended", flip.call(0).optString("state"));
        assertEquals("over", flip.last("gone").optString("why"));
        assertFalse(sound.open);
        clock.advance(1000);
        assertTrue(flip.closed);
        assertFalse(board.busy());
        assertEquals(1, air.log.size());
        assertEquals("answered", air.log.get(0).optString("how"));
        assertFalse(air.log.get(0).has("home"));
    }

    @Test
    public void unansweredItGoesToVoicemailAndIsMissed() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        board.over(A, "missed");
        assertEquals("missed", air.last("stop").optString("why"));
        assertEquals("missed", phone.last("gone").optString("why"));
        assertEquals("missed", air.log.get(0).optString("how"));
        assertTrue(line.did.isEmpty());
        assertNull(offer(A, FLIP, "for", "ring"));
        assertEquals("over", air.last("no").optString("why"));
        assertEquals(0, board.partyCount());
    }

    @Test
    public void declinedOnADeviceEvenBeforeItConnected() {
        rings(A);
        board.heard(A, Wire.obj("t", "decline"));
        assertEquals("[decline a]", line.did.toString());
        board.over(A, "declined");
        assertEquals("declined", air.last("stop").optString("why"));
        assertEquals("declined", air.log.get(0).optString("how"));

        rings(B);
        FakeConnection phone = offer(B, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "decline");
        assertEquals("[decline a, decline b]", line.did.toString());
    }

    @Test
    public void answeredAtThePhoneItself() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        board.line(A, "active", false, "+15555550100", "", 1);
        assertEquals("home", air.last("stop").optString("why"));
        assertEquals("home", phone.last("gone").optString("why"));
        assertFalse("its sound stays on that phone", sound.open);
        board.heard(A, Wire.obj("t", "decline"));
        assertTrue(line.did.isEmpty());
        // another call comes while someone is talking there: the devices aren't rung
        rings(B);
        assertEquals(1, air.rings);
        board.over(B, "missed");
        board.over(A, "remote");
        assertTrue(air.log.get(1).optBoolean("home"));
    }

    @Test
    public void aDevicesOwnCallIsPlacedOnlyOnceItIsConnected() {
        FakeConnection phone = offer(A, PHONE, "for", "dial", "num", "(801) 555-0123");
        assertTrue("a request alone dials nothing", line.did.isEmpty());
        phone.opens();
        assertEquals("[place 8015550123]", line.did.toString());
        assertEquals(A, board.placing());
        assertTrue(phone.sound);
        board.line(A, "dialing", true, "8015550123", "", 1);
        assertNull(board.placing());
        assertTrue("the ringing tone comes from the line", sound.open);
        assertFalse(sound.live);
        assertEquals("dialing", phone.call(0).optString("state"));
        board.line(A, "active", true, "8015550123", "", 1);
        assertEquals("active", phone.call(0).optString("state"));
        assertTrue(sound.live);
        board.over(A, "remote");
        assertEquals("over", phone.last("gone").optString("why"));
        assertTrue(air.log.get(0).optBoolean("out"));
        assertFalse(air.log.get(0).has("home"));
    }

    @Test
    public void aRequestThatNeverConnectsIsDropped() {
        offer(A, PHONE, "for", "dial", "num", "8015550123");
        clock.advance(Switchboard.CONNECT_MS + 1);
        assertEquals("unreachable", air.last("no").optString("why"));
        assertTrue(line.did.isEmpty());
        assertTrue(air.legs.get(PHONE).closed);
        assertEquals(0, board.partyCount());
    }

    @Test
    public void emergencyNumbersAreNeverDialled() {
        assertNull(offer(A, PHONE, "for", "dial", "num", "911"));
        assertEquals("emergency", air.last("no").optString("why"));
        assertNull(offer(A, FLIP, "for", "dial", "num", "9-1-1"));
        assertTrue(line.did.isEmpty());
    }

    @Test
    public void aConversationsNumberIsLookedUpHere() {
        offer(A, PHONE, "for", "dial", "conv", "ann").opens();
        assertEquals("[place +15550100100]", line.did.toString());
        assertNull(offer(B, FLIP, "for", "dial", "conv", "nobody"));
        assertEquals("number", air.last("no").optString("why"));
    }

    @Test
    public void oneCallAtATime() {
        FakeConnection phone = offer(A, PHONE, "for", "dial", "num", "8015550123");
        FakeConnection flip = offer(B, FLIP, "for", "dial", "num", "8015550124");
        phone.opens();
        flip.opens();
        assertEquals("[place 8015550123]", line.did.toString());
        assertEquals("busy", flip.last("gone").optString("why"));
        assertNull(offer("c".repeat(32), THIRD, "for", "dial", "num", "8015550125"));
        assertEquals("busy", air.last("no").optString("why"));
    }

    @Test
    public void whatAndroidWontPlaceIsSaid() {
        line.no = "permission";
        FakeConnection phone = offer(A, PHONE, "for", "dial", "num", "8015550123");
        phone.opens();
        assertEquals("permission", phone.last("gone").optString("why"));
        assertFalse(board.busy());

        line.no = null;
        FakeConnection again = offer(B, FLIP, "for", "dial", "num", "8015550123");
        again.opens();
        clock.advance(Switchboard.PLACE_MS + 1);   // it never shows up
        assertEquals("failed", again.last("gone").optString("why"));
        assertFalse(board.busy());
    }

    @Test
    public void hungUpBeforeAndroidGotThatFar() {
        FakeConnection phone = offer(A, PHONE, "for", "dial", "num", "8015550123");
        phone.opens();
        phone.says("t", "hang");
        assertFalse(board.busy());
        assertEquals("[place 8015550123]", line.did.toString());
        // called again at once: not before the first one is out of the way
        FakeConnection again = offer(B, FLIP, "for", "dial", "num", "8015550124");
        again.opens();
        assertEquals("[place 8015550123]", line.did.toString());
        board.line(A, "dialing", true, "8015550123", "", 1);   // Android shows it only now, and nobody wants it any more
        assertNull(board.ownerLeg());
        assertEquals("[place 8015550123, hangup a]", line.did.toString());
        clock.advance(500);
        assertEquals("[place 8015550123, hangup a]", line.did.toString());
        board.over(A, "local");
        clock.advance(200);
        assertEquals("[place 8015550123, hangup a, place 8015550124]", line.did.toString());
        assertEquals(FLIP, board.ownerLeg());
    }

    @Test
    public void calledAgainRightAfterHangingUp() {
        FakeConnection phone = offer(A, PHONE, "for", "dial", "num", "8015550123");
        phone.opens();
        board.line(A, "dialing", true, "8015550123", "", 1);
        phone.says("t", "hang");
        FakeConnection again = offer(B, PHONE.replace('1', '4'), "for", "dial", "num", "8015550123");
        assertNotNull("not refused for a call that's ending", again);
        again.opens();
        assertEquals("[place 8015550123, hangup a]", line.did.toString());
        board.over(A, "local");
        assertEquals("over", phone.last("gone").optString("why"));
        clock.advance(200);
        assertEquals("[place 8015550123, hangup a, place 8015550123]", line.did.toString());
        // a line that never gets free is a busy one
        board.line(B, "dialing", true, "8015550123", "", 1);
        again.says("t", "hang");
        FakeConnection third = offer("c".repeat(32), THIRD, "for", "dial", "num", "8015550123");
        third.opens();
        clock.advance(10_000);
        assertEquals("busy", third.last("gone").optString("why"));
    }

    @Test
    public void aConnectionThatIsNoMoreBeginsNothingAgain() {
        FakeConnection phone = offer(A, PHONE, "for", "dial", "num", "8015550123");
        phone.opens();
        board.line(A, "active", true, "8015550123", "", 1);
        board.over(A, "remote");
        clock.advance(2_000);
        assertFalse(board.busy());
        // the device never heard of the end, and tries to mend its connection
        board.heard(A, Wire.obj("t", "offer", "leg", PHONE, "i", 2, "sdp", "again", "for", "dial", "num", "8015550123"));
        assertEquals("over", air.last("no").optString("why"));
        assertEquals(0, board.partyCount());
        assertEquals("nobody is called a second time", "[place 8015550123]", line.did.toString());
    }

    @Test
    public void theLastWordGoesThroughTheInboxWhenTheConnectionStruggles() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        assertNull(air.last("no"));
        phone.state(Connection.State.SHAKY);
        board.over(A, "remote");
        assertEquals("over", phone.last("gone").optString("why"));
        assertEquals("over", air.last("no").optString("why"));
        assertEquals(PHONE, air.last("no").optString("leg"));
    }

    @Test
    public void aCallThatWaitedRingsLikeAnyOtherOnceTheFirstIsOver() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        board.line(B, "ringing", false, "8015550123", "Bo", 1);
        assertEquals(1, air.rings);
        phone.says("t", "hang", "id", A);
        assertEquals("[answer a, hangup a]", line.did.toString());
        board.over(A, "local");
        assertEquals("over", phone.last("gone").optString("why"));
        assertNull(board.ownerLeg());
        assertFalse(sound.open);
        assertEquals("every device rings for the one that waited", 2, air.rings);
        assertEquals(B, air.last("ring").optString("call"));
        FakeConnection flip = offer(B, FLIP, "for", "ring");
        flip.opens();
        flip.says("t", "take");
        assertEquals(FLIP, board.ownerLeg());
        assertEquals("[answer a, hangup a, answer b]", line.did.toString());
        board.over(B, "remote");
        assertEquals("nothing is left to ring", 2, air.rings);
    }

    @Test
    public void aCallThatCameWhileSomebodyWasOnThePhoneItselfRingsOnceTheyreDone() {
        rings(A);
        board.line(A, "active", false, "+15555550100", "", 1);   // taken at home
        rings(B);
        assertEquals(1, air.rings);
        board.over(A, "local");
        assertEquals(2, air.rings);
        assertEquals(B, air.last("ring").optString("call"));
    }

    @Test
    public void aCallBeingMadeIsntEndedByOneThatStoppedRinging() {
        FakeConnection phone = offer(A, PHONE, "for", "dial", "num", "8015550123");
        phone.opens();
        rings(B);   // somebody calls in the moment before Android shows it
        board.over(B, "missed");
        assertNull(phone.last("gone"));
        board.line(A, "dialing", true, "8015550123", "", 1);
        assertEquals(PHONE, board.ownerLeg());
    }

    @Test
    public void aDeviceThatLosesItsConnectionCanComeBack() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        phone.state(Connection.State.SHAKY);
        clock.advance(Switchboard.LOST_MS - 1000);
        assertEquals("[answer a]", line.did.toString());
        phone.state(Connection.State.CONNECTED);
        clock.advance(Switchboard.LOST_MS * 2);
        assertEquals("[answer a]", line.did.toString());

        // gone for good, and back on another leg in time
        phone.state(Connection.State.LOST);
        clock.advance(5_000);
        FakeConnection back = offer(A, FLIP, "for", "join");
        back.opens();
        assertEquals(FLIP, board.ownerLeg());
        assertTrue(back.sound);
        assertEquals("moved", phone.last("gone").optString("why"));
        assertEquals("active", back.call(0).optString("state"));
        clock.advance(Switchboard.LOST_MS * 2);
        assertEquals("[answer a]", line.did.toString());

        // gone for good, and not back: the caller isn't left with silence
        back.state(Connection.State.LOST);
        clock.advance(Switchboard.LOST_MS + 1);
        assertEquals("[answer a, hangup a]", line.did.toString());
        board.over(A, "local");
        assertFalse(board.busy());
        assertFalse(sound.open);
    }

    @Test
    public void aDeviceThatClosesItsConnectionIsDoneAndItsWordToHangUpMayBeLost() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring"), flip = offer(A, FLIP, "for", "ring");
        phone.opens();
        flip.opens();
        flip.leaves();
        assertEquals("one that only rang is forgotten", 1, board.partyCount());
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        phone.leaves();
        clock.advance(Switchboard.CLOSED_MS - 100);
        assertEquals("its last words have a moment", "[answer a]", line.did.toString());
        clock.advance(200);
        assertEquals("[answer a, hangup a]", line.did.toString());
        assertNull(board.ownerLeg());
        board.over(A, "local");
        assertFalse(sound.open);
        assertEquals("answered", air.log.get(0).optString("how"));
    }

    @Test
    public void theCallGoesOnWhenItsTakenUpElsewhereInTime() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        phone.leaves();
        offer(A, FLIP, "for", "join").opens();
        clock.advance(Switchboard.LOST_MS * 2);
        assertEquals(FLIP, board.ownerLeg());
        assertEquals("[answer a]", line.did.toString());
    }

    @Test
    public void aDeviceGoneBeforeLeavesNothingWaitingForTheNext() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        phone.state(Connection.State.LOST);
        clock.advance(5_000);
        board.heard(A, Wire.obj("t", "bye", "leg", PHONE));
        board.over(A, "local");

        FakeConnection flip = offer(B, FLIP, "for", "dial", "num", "8015550123");
        flip.opens();
        board.line(B, "active", true, "8015550123", "", 1);
        flip.state(Connection.State.LOST);
        clock.advance(Switchboard.LOST_MS - 1_000);
        assertEquals("[answer a, hangup a, place 8015550123]", line.did.toString());
        clock.advance(2_000);
        assertEquals("its own time was up, not the first one's", "[answer a, hangup a, place 8015550123, hangup b]", line.did.toString());
    }

    @Test
    public void aNewRoundOnTheSameLegIsAnswered() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.heard(A, Wire.obj("t", "offer", "leg", PHONE, "i", 2, "sdp", "again"));
        assertEquals(2, phone.round);
        assertEquals("answer to again", air.last("answer").optString("sdp"));
        assertEquals(PHONE, board.ownerLeg());
    }

    @Test
    public void aSecondCallWhileTalking() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        board.line(B, "ringing", false, "8015550123", "Bo", 1);
        assertEquals("only the device in the call hears of it", 1, air.rings);
        assertEquals(2, phone.last("state").optJSONArray("calls").length());
        assertEquals("Bo", phone.call(1).optString("name"));
        phone.says("t", "take", "id", B);
        assertEquals("[answer a, answer b]", line.did.toString());
        board.line(A, "held", false, "+15555550100", "", 1);
        board.line(B, "active", false, "8015550123", "Bo", 1);
        phone.says("t", "hold", "id", A, "on", false);
        phone.says("t", "merge");
        assertEquals("[answer a, answer b, unhold a, merge b]", line.did.toString());
        // the one talking ends: the one on hold takes its place
        board.over(B, "remote");
        assertEquals("[answer a, answer b, unhold a, merge b, unhold a]", line.did.toString());
        assertEquals(PHONE, board.ownerLeg());
        board.line(A, "active", false, "+15555550100", "", 1);
        board.over(A, "remote");
        assertNull(board.ownerLeg());
        assertEquals(2, air.log.size());
    }

    @Test
    public void mergedCallsGoOnAsOneWhicheverOrderAndroidTellsItIn() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        board.line(B, "ringing", false, "8015550123", "Bo", 1);
        phone.says("t", "take", "id", B);
        board.line(A, "held", false, "+15555550100", "", 1);
        board.line(B, "active", false, "8015550123", "Bo", 1);
        phone.says("t", "merge");
        // Both are part of the conference before the conference itself is there to be seen.
        board.line(A, "joined", false, "+15555550100", "", 1);
        board.line(B, "joined", false, "8015550123", "Bo", 1);
        assertEquals("the device keeps its call", PHONE, board.ownerLeg());
        assertTrue(sound.open);
        line.did.clear();
        phone.says("t", "hang");
        assertEquals("and can end it even now", "[hangup a, hangup b]", line.did.toString());
        line.did.clear();
        String c = "c".repeat(32);
        board.line(c, "active", false, "", "Conference call", 1);
        assertEquals("Conference call", phone.call(2).optString("name"));
        assertEquals("joined", phone.call(0).optString("state"));
        phone.says("t", "hang");
        assertEquals("the conference takes its people along", "[hangup c]", line.did.toString());
        board.over(c, "local");
        assertEquals(PHONE, board.ownerLeg());
        board.over(A, "local");
        board.over(B, "local");
        assertNull(board.ownerLeg());
        assertFalse(sound.open);
        assertEquals("over", phone.last("gone").optString("why"));
    }

    @Test
    public void anEarlyWordWaitsForTheOfferItBelongsTo() {
        rings(A);
        board.heard(A, Wire.obj("t", "cand", "leg", PHONE, "i", 1, "c", new JSONArray().put(Wire.obj("c", "one"))));
        board.heard(A, Wire.obj("t", "cand", "leg", PHONE, "i", 1, "c", new JSONArray().put(Wire.obj("c", "two"))));
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        assertEquals("[one, two]", phone.ways.toString());
    }

    @Test
    public void aSecondCallNobodyTakesIsMissedAndTheFirstGoesOn() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring");
        phone.opens();
        phone.says("t", "take");
        board.line(A, "active", false, "+15555550100", "", 1);
        board.line(B, "ringing", false, "8015550123", "Bo", 1);
        phone.says("t", "decline", "id", B);
        assertEquals("[answer a, decline b]", line.did.toString());
        board.over(B, "declined");
        assertEquals(PHONE, board.ownerLeg());
        assertTrue(sound.open);
        assertEquals("[answer a, decline b]", line.did.toString());
        assertEquals("declined", air.log.get(0).optString("how"));
    }

    @Test
    public void switchedOffNothingRingsAndNothingIsPlaced() {
        board.setOn(false);
        rings(A);
        assertEquals(0, air.rings);
        board.over(A, "missed");
        assertNull(offer(B, PHONE, "for", "dial", "num", "8015550123"));
        assertEquals("off", air.last("no").optString("why"));
        assertEquals("still in the list", 1, air.log.size());
    }

    @Test
    public void whatADeviceSaidWhileItsConnectionWasBeingMadeIsKept() {
        air.slow = true;
        rings(A);
        offer(A, PHONE, "for", "ring");
        assertNull(air.last("answer"));
        air.waiting.remove(0).run();
        assertNotNull(air.last("answer"));

        offer(A, FLIP, "for", "ring");
        board.heard(A, Wire.obj("t", "bye", "leg", FLIP));
        air.waiting.remove(0).run();
        assertTrue("it left before there was anything to connect to", air.legs.get(FLIP).closed);
        assertEquals(1, board.partyCount());

        air.none = true;
        offer(A, THIRD, "for", "ring");
        air.waiting.remove(0).run();
        assertEquals("unreachable", air.last("no").optString("why"));
        assertEquals(1, board.partyCount());
    }

    @Test
    public void onlyTheDeviceInTheCallCanActOnIt() {
        rings(A);
        FakeConnection phone = offer(A, PHONE, "for", "ring"), flip = offer(A, FLIP, "for", "ring");
        phone.opens();
        flip.opens();
        flip.says("t", "hang");
        flip.says("t", "tone", "d", "1");
        assertTrue(line.did.isEmpty());
        phone.says("t", "take");
        flip.says("t", "decline");
        flip.says("t", "hang");
        assertEquals("[answer a]", line.did.toString());
        phone.says("t", "sound");
        assertEquals(1, sound.retries);
    }

    @Test
    public void numbersAsPeopleWriteThem() {
        assertEquals("8015550123", Switchboard.number("(801) 555-0123"));
        assertEquals("+18015550123", Switchboard.number("+1 801.555.0123"));
        assertEquals("*86", Switchboard.number("*86"));
        assertEquals("8015550123,,42#", Switchboard.number("801 555 0123,,42#"));
        assertEquals("voicemail", Switchboard.number("voicemail"));
        assertEquals("", Switchboard.number("Ann"));
        assertEquals("", Switchboard.number("1+2"));
        assertEquals("", Switchboard.number(""));
    }
}
