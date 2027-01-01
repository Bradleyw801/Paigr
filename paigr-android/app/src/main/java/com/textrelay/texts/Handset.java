package com.textrelay.texts;

import com.textrelay.calls.Connection;
import com.textrelay.calls.Wire;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * This phone's side of a call (PROTOCOL.md, Calls). The relay phone carries it on its SIM; this connects to that phone
 * while it rings and has it answer once the person does, or asks it to call someone. What the two say to set up goes
 * through the inbox, sealed; the sound goes straight between them.
 *
 * <p>It draws nothing and makes no sound of its own: Calls does, from the State it is given each time something
 * changes. Everything runs on the one thread it is given. The web page's handset.js is this, step for step.
 */
final class Handset {
    enum Phase {
        IDLE,
        /** A call is coming in. */
        RINGING,
        /** Answered here; the relay phone hasn't said so yet. */
        ANSWERING,
        /** A call from here: reaching the relay phone. */
        STARTING,
        /** The relay phone is calling; the other side hasn't answered. */
        CALLING, TALKING, ENDED
    }

    /** One of the calls the relay phone is in, as it last said. */
    static final class Line {
        final String id, state, num, name, conv;
        final boolean out;
        final int sim;
        final long secs;

        Line(JSONObject o) {
            id = o.optString("id", "");
            state = o.optString("state", "");
            num = o.optString("num", "");
            name = o.optString("name", "");
            conv = o.optString("conv", "");
            out = o.optBoolean("out");
            sim = o.optInt("sim", 0);
            secs = o.optLong("secs", -1);
        }

        boolean is(String s) {
            return state.equals(s);
        }
    }

    /** Everything a screen needs to know, at one moment. */
    static final class State {
        Phase phase = Phase.IDLE;
        /** The call this began with, and who the one talking is with: a name and a conversation where known. */
        String call = "", num = "", name = "", conv = "";
        boolean out;
        int sim;
        /** Why it ended, as a code (CallWords). */
        String why = "";
        /** To the relay phone: "", "connecting", "ok" or "shaky". */
        String link = "";
        /** The call's sound on the relay phone: "", "opening", "ok" or "none"; and whether anything has come down the line. */
        String sound = "";
        boolean heard, muted, onHold;
        /** When it was answered, by this phone's own running clock; 0 before. */
        long since;
        /** A second call coming in, and one on hold beside the one talking. */
        Line waiting, held;
        /** Who is in the conference this is. */
        List<Line> people = Collections.emptyList();
        /** The last thing the relay phone couldn't do in this call, as a code, and how many such there were. */
        String cant = "";
        int note;
        /** Every call the relay phone is in. */
        List<Line> all = Collections.emptyList();

        boolean busy() {
            return phase != Phase.IDLE && phase != Phase.ENDED;
        }

        /** In a call, or on the way into one: its sound is this phone's. */
        boolean inCall() {
            return busy() && phase != Phase.RINGING;
        }
    }

    interface Air {
        /** Says something to the relay phone through the inbox, one thing after the other. */
        void say(String call, JSONObject words);

        /** A connection for a leg of this phone's, or a code for why there is none. */
        void connection(String leg, Connection.Events events, BiConsumer<Connection, String> then);
    }

    /** How long the relay phone has to answer this phone's first word, and the two to get through to each other. */
    static final long ANSWER_MS = 11_000, CONNECT_MS = 20_000;
    /** While it rings, a phone that can't get through tries afresh this often. */
    static final long AGAIN_MS = 7_000;
    /** A connection that went quiet: another round after this long, and again this often, until it's given up. */
    static final long SHAKY_MS = 2_500, ROUND_MS = 6_000, LOST_MS = 33_000;
    /** One the relay phone closed: how long its word for why has to get here before it's asked. */
    static final long CLOSED_MS = 400;
    static final long RING_MS = 100_000, HANGUP_MS = 1_500, OVER_MS = 2_600;

    private final ScheduledExecutorService exec;
    private final Air air;
    private final Consumer<State> changed;
    private final LongSupplier clock;
    private final Set<ScheduledFuture<?>> timers = new HashSet<>();
    /** Calls that are done, so a late word about one starts nothing. */
    private final Map<String, Boolean> over = new LinkedHashMap<String, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
            return size() > 60;
        }
    };

    private Phase phase = Phase.IDLE;
    private String call = "", num = "", name = "", conv = "", why = "", link = "", sound = "", endedBy = "", cant = "";
    private int notes;
    private boolean out, heard, muted, take;
    private int sim;
    private long since;
    private List<Line> lines = new ArrayList<>();

    /** This phone's connection: being made, made, and whether it ever got through. */
    private String asking = "";
    private Connection leg;
    private String want = "";
    private boolean through, answered;
    private ScheduledFuture<?> round, lost;
    /** A call that came in while this phone was busy with another: it rings once that's over, if it still does by then. */
    private String nextCall = "";
    private JSONObject next;
    private long nextAt;

    /** @param clock milliseconds that only go forward (the phone's time since it started) */
    Handset(ScheduledExecutorService exec, Air air, LongSupplier clock, Consumer<State> changed) {
        this.exec = exec;
        this.air = air;
        this.clock = clock;
        this.changed = changed;
    }

    private void reset() {
        phase = Phase.IDLE;
        call = num = name = conv = why = link = sound = endedBy = cant = "";
        out = heard = muted = take = false;
        sim = 0;
        since = 0;
        lines = new ArrayList<>();
        asking = "";
        through = answered = false;
    }

    boolean busy() {
        return phase != Phase.IDLE && phase != Phase.ENDED;
    }

    /** The call the person is in, of all those the relay phone has. */
    private Line main() {
        for (String s : new String[] { "active", "dialing", "held" }) for (Line l : lines) if (l.is(s)) return l;
        for (Line l : lines) if (l.id.equals(call)) return l;
        return null;
    }

    State state() {
        State s = new State();
        Line m = main();
        boolean own = m == null || m.id.equals(call);   // the call this began with, which this phone may know a name for
        s.phase = phase;
        s.call = call;
        s.num = m != null && !m.num.isEmpty() ? m.num : own ? num : "";
        s.name = m != null && !m.name.isEmpty() ? m.name : own ? name : "";
        s.conv = m != null && !m.conv.isEmpty() ? m.conv : own ? conv : "";
        s.out = m != null ? m.out : out;
        s.sim = m != null && m.sim > 0 ? m.sim : sim;
        s.why = why;
        s.link = link;
        s.sound = sound;
        s.heard = heard;
        s.muted = muted;
        s.since = since;
        s.onHold = m != null && m.is("held");
        List<Line> people = new ArrayList<>();
        for (Line l : lines) {
            if (l.is("joined")) people.add(l);
            if (m != null && l.id.equals(m.id)) continue;
            if (l.is("ringing") && phase == Phase.TALKING && s.waiting == null) s.waiting = l;
            if (l.is("held") && s.held == null) s.held = l;
        }
        s.people = people;
        s.cant = cant;
        s.note = notes;
        s.all = lines;
        return s;
    }

    private void tell() {
        changed.accept(state());
    }

    // ------------------------------------------------------------------ what the relay phone says through the inbox

    /** Words from the relay phone, opened with the inbox's key as this call's. */
    void heardFromRelay(String about, JSONObject s) {
        String t = s.optString("t", "");
        if ("ring".equals(t)) {
            ring(about, s);
            return;
        }
        if ("stop".equals(t)) {
            over.put(about, true);
            if (nextCall.equals(about)) next = null;
            if (!call.equals(about) || !busy() || leg != null && leg.id().equals(s.optString("leg", ""))) return;
            String by = s.optString("why", "");
            if (phase == Phase.RINGING || phase == Phase.ANSWERING) end("answered".equals(by) ? "elsewhere" : by.isEmpty() ? "missed" : by);
            return;
        }
        if (leg == null || !call.equals(about) || !leg.id().equals(s.optString("leg", ""))) return;
        switch (t) {
            case "answer":
                answered = true;
                leg.answered(s.optInt("i", 0), s.optString("sdp", ""));
                break;
            case "cand": leg.candidates(s.optInt("i", 0), s.optJSONArray("c")); break;
            case "no": refused(s.optString("why", "failed")); break;
            default: break;
        }
    }

    private void ring(String id, JSONObject s) {
        if (over.containsKey(id)) return;
        if (busy()) {
            if (!call.equals(id)) {
                nextCall = id;
                next = s;
                nextAt = clock.getAsLong();
            }
            return;
        }
        long ts = s.optLong("ts", 0);
        if (ts > 0 && Math.abs(System.currentTimeMillis() - ts) > Wire.FRESH_MS) return;   // long over (phones' clocks differ by a little)
        letGo();
        stopTimers();
        reset();
        phase = Phase.RINGING;
        call = id;
        num = s.optString("num", "");
        name = s.optString("name", "");
        conv = s.optString("conv", "");
        sim = s.optInt("sim", 0);
        tell();
        connect("ring");
        later(() -> {
            if (call.equals(id) && phase == Phase.RINGING) end("missed");
        }, RING_MS);
    }

    /** The relay phone's word for why it's over, as this phone has it. */
    private String endOf(String by) {
        switch (by) {
            case "answered": return "elsewhere";
            case "busy": return "line";
            case "over": return phase == Phase.RINGING || phase == Phase.ANSWERING ? "missed" : endedBy.isEmpty() ? "over" : endedBy;
            default: return by;
        }
    }

    /** It can't be done, or is over, and why. While it still rings, that only means trying once more. */
    private void refused(String by) {
        if (phase == Phase.ENDED) {
            finish();
            return;
        }
        if (phase == Phase.RINGING && !"over".equals(by) && !"answered".equals(by)) {
            dropLeg();
            link = "connecting";
            later(() -> {
                if (phase == Phase.RINGING && leg == null && asking.isEmpty()) connect("ring");
            }, 1_500);
            return;
        }
        end(endOf(by));
    }

    // ------------------------------------------------------------------ what the person does

    /** Answers the call that's ringing. */
    void answer() {
        if (phase != Phase.RINGING) return;
        String id = call;
        phase = Phase.ANSWERING;
        take = true;
        tell();
        takeNow();
        later(() -> {
            if (call.equals(id) && phase == Phase.ANSWERING && (leg == null || !leg.isOpen())) leave("unreachable");
        }, CONNECT_MS);
    }

    private void takeNow() {
        if (!take || leg == null || !leg.isOpen()) return;
        take = false;
        leg.setSound(true);
        leg.send(Wire.obj("t", "take", "id", call));
    }

    void decline() {
        if (phase != Phase.RINGING) return;
        if (leg != null) leg.send(Wire.obj("t", "decline", "id", call));
        air.say(call, Wire.obj("t", "decline"));   // both ways: the connection closes now, and may take the word with it
        end("declined");
    }

    /** Calls a number, or the person a conversation is with, as the call `id` (Wire.newCall). False while another is on. */
    boolean dial(String id, String number, String called, String with, int onSim) {
        if (busy()) return false;
        letGo();
        stopTimers();
        reset();
        phase = Phase.STARTING;
        out = true;
        call = id;
        num = number == null ? "" : number;
        name = called == null ? "" : called;
        conv = with == null ? "" : with;
        sim = onSim;
        tell();
        connect("dial");
        return true;
    }

    void hangUp() {
        if (!busy()) return;
        if (phase == Phase.RINGING) {
            decline();
            return;
        }
        String id = call;
        if (leg != null && leg.isOpen()) {
            leg.send(Wire.obj("t", "hang"));
            boolean sure = "ok".equals(link);
            if (!sure) bye();   // over a connection that struggles it may not get there
            leg.setMuted(true);
            phase = Phase.ENDED;   // nothing more to say; the relay phone's own word closes it
            why = "over";
            tell();
            later(() -> {
                if (!call.equals(id)) return;
                if (sure) bye();   // no word back: it didn't get there after all
                finish();
            }, HANGUP_MS);
            return;
        }
        if (phase == Phase.ANSWERING) air.say(id, Wire.obj("t", "decline"));
        leave("over");
    }

    /** Tells the relay phone through the inbox that this phone is done, whatever became of the connection. */
    private void bye() {
        if (leg != null) air.say(call, Wire.obj("t", "bye", "leg", leg.id()));
    }

    void mute(boolean on) {
        muted = on;
        if (leg != null) leg.setMuted(on);
        tell();
    }

    void keys(String digits) {
        say(Wire.obj("t", "tone", "d", digits));
    }

    void hold(boolean on) {
        Line m = main();
        if (m != null) hold(m.id, on);
    }

    void hold(String one, boolean on) {
        say(Wire.obj("t", "hold", "id", one, "on", on));
    }

    /** The call on hold takes the place of the one talking. */
    void swap() {
        Line h = state().held;
        if (h != null) say(Wire.obj("t", "hold", "id", h.id, "on", false));
    }

    void merge() {
        say(Wire.obj("t", "merge"));
    }

    /** Calls someone else from the call that's on, which waits on hold meanwhile. */
    void add(String id, String number, String with, int onSim) {
        say(Wire.obj("t", "call", "id", id, "num", number == null || number.isEmpty() ? null : number,
                "conv", with == null || with.isEmpty() ? null : with, "sim", onSim > 0 ? onSim : null));
    }

    void answerSecond() {
        Line w = state().waiting;
        if (w != null) say(Wire.obj("t", "take", "id", w.id));
    }

    void declineSecond() {
        Line w = state().waiting;
        if (w != null) say(Wire.obj("t", "decline", "id", w.id));
    }

    /** Ends one of the calls and keeps the other. */
    void hangUp(String one) {
        say(Wire.obj("t", "hang", "id", one));
    }

    /** Nothing is heard: the relay phone tries another way to the call's sound. */
    void fixSound() {
        say(Wire.obj("t", "sound"));
    }

    private void say(JSONObject words) {
        if (leg != null) leg.send(words);
    }

    /** How the connection is doing, for the details a person can look at. */
    void stats(Consumer<JSONObject> then) {
        if (leg != null) leg.stats(then);
    }

    // ------------------------------------------------------------------ the connection

    private void connect(String what) {
        String id = call, mine = Wire.newLeg();
        boolean ringing = phase == Phase.RINGING;
        want = what;
        link = "connecting";
        asking = mine;
        through = answered = false;
        air.connection(mine, events, (made, no) -> {
            if (!call.equals(id) || !busy() || !mine.equals(asking)) {
                if (made != null) made.close();
                return;
            }
            asking = "";
            if (made == null) {
                if ("unreachable".equals(no) || no == null) refused("unreachable");
                else end(no);   // the inbox's plan or limit
                return;
            }
            leg = made;
            made.offer();
            later(() -> {
                if (leg != made || through) return;
                if (phase == Phase.RINGING || phase == Phase.ANSWERING && ringing) {
                    dropLeg();
                    connect("ring");
                } else if (!answered) leave("unreachable");
            }, ringing ? AGAIN_MS : ANSWER_MS);
            later(() -> {
                if (leg == made && !through && phase == Phase.STARTING) leave("unreachable");
            }, CONNECT_MS);
        });
    }

    private void dropLeg() {
        Connection was = leg;
        leg = null;
        asking = "";
        if (was != null) was.close();
    }

    /** Another call begins before the relay phone closed the last one's connection: that one gets a moment to say so. */
    private void letGo() {
        Connection was = leg;
        leg = null;
        asking = "";
        if (was != null) exec.schedule(was::close, 800, TimeUnit.MILLISECONDS);
    }

    private final Connection.Events events = new Connection.Events() {
        @Override
        public void onLocal(Connection c, String type, int i, String sdp) {
            if (c != leg) return;
            answered = false;
            boolean dial = "dial".equals(want);
            air.say(call, Wire.obj("t", type, "leg", c.id(), "i", i, "sdp", sdp, "ts", System.currentTimeMillis(), "for", want,
                    "num", dial && !num.isEmpty() ? num : null, "conv", dial && num.isEmpty() && !conv.isEmpty() ? conv : null,
                    "sim", dial && sim > 0 ? sim : null));
        }

        @Override
        public void onCandidates(Connection c, int i, JSONArray list) {
            if (c == leg) air.say(call, Wire.obj("t", "cand", "leg", c.id(), "i", i, "c", list));
        }

        @Override
        public void onState(Connection c, Connection.State s) {
            if (c == leg) connectionIs(s);
        }

        @Override
        public void onOpen(Connection c) {
            if (c != leg) return;
            through = true;
            link = "ok";
            takeNow();
            if (out) leg.setSound(true);
            if (muted) leg.setMuted(true);
            tell();
        }

        @Override
        public void onClosed(Connection c) {
            if (c == leg) closed();
        }

        @Override
        public void onMessage(Connection c, JSONObject m) {
            if (c == leg) told(m);
        }
    };

    /**
     * The relay phone closed its end, or its app is gone. Its word for why may be on its way; if not, asking for another
     * round brings it: for a connection that's no more the answer is that it's over.
     */
    private void closed() {
        if (phase == Phase.ENDED) {
            finish();
            return;
        }
        if (busy()) struggles(CLOSED_MS);
    }

    /** What the relay phone says once the two are connected. */
    private void told(JSONObject m) {
        String t = m.optString("t", "");
        if ("gone".equals(t)) {
            if (phase == Phase.ENDED) {
                finish();
                return;
            }
            end(endOf(m.optString("why", "over")));
            return;
        }
        if ("cant".equals(t)) {
            cant = m.optString("why", "failed");
            notes++;
            tell();
            return;
        }
        JSONArray list = m.optJSONArray("calls");
        if (!"state".equals(t) || list == null) return;
        List<Line> now = new ArrayList<>();
        for (int i = 0; i < list.length() && i < 12; i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            Line l = new Line(o);
            if (!l.is("ended")) now.add(l);
            else endedBy = "busy".equals(o.optString("why")) ? "busy" : "failed".equals(o.optString("why")) ? "failed" : "";   // the other side's, for the last word
        }
        lines = now;
        sound = m.optString("sound", "");
        heard = m.optBoolean("heard");
        if (phase == Phase.ENDED) return;
        Line l = main();
        if (l != null) {
            if (phase != Phase.RINGING && (l.is("active") || l.is("held"))) {
                phase = Phase.TALKING;
                if (l.secs >= 0) {
                    long began = clock.getAsLong() - l.secs * 1000;
                    if (since == 0 || Math.abs(began - since) > 1_500) since = began;   // whole seconds: no jumping back and forth
                }
            } else if (phase == Phase.STARTING && l.is("dialing")) phase = Phase.CALLING;
        }
        tell();
    }

    private void connectionIs(Connection.State s) {
        if (!busy()) return;
        if (s == Connection.State.CONNECTED) {
            cancel(round);
            cancel(lost);
            round = lost = null;
            link = "ok";
        } else if ((s == Connection.State.SHAKY || s == Connection.State.LOST) && through) {
            struggles(s == Connection.State.LOST ? 0 : SHAKY_MS);
            return;
        } else return;
        tell();
    }

    private void struggles(long wait) {
        link = "shaky";
        if (lost == null) lost = later(() -> leave("lost"), LOST_MS);
        if (round == null) rounds(wait);
        tell();
    }

    /** Another round, and another, until it's through or given up. */
    private void rounds(long wait) {
        round = later(() -> {
            if (leg == null || !"shaky".equals(link)) return;
            leg.restart();
            rounds(ROUND_MS);
        }, wait);
    }

    /** This phone has another network now: the connection finds it without waiting to miss the old one. */
    void networkChanged() {
        if (busy() && leg != null && through) leg.restart();
    }

    // ------------------------------------------------------------------ the end

    /** Leaves it, for a reason of this phone's own ("mic", "lost"): the relay phone may still be in it, and hears so. */
    void leave(String by) {
        if (!busy()) return;
        bye();
        end(by);
    }

    private void end(String by) {
        if (!busy()) return;
        over.put(call, true);
        phase = Phase.ENDED;
        why = by;
        finish();
    }

    private void finish() {
        over.put(call, true);
        stopTimers();
        dropLeg();
        tell();
        String id = call;
        if (next != null) later(() -> {
            String waited = nextCall;
            JSONObject s = next;
            next = null;
            if (s != null && clock.getAsLong() - nextAt < RING_MS) ring(waited, s);
        }, 400);
        later(() -> {
            if (!call.equals(id) || phase != Phase.ENDED) return;
            reset();
            tell();
        }, OVER_MS);
    }

    // ------------------------------------------------------------------ time

    private ScheduledFuture<?> later(Runnable r, long ms) {
        ScheduledFuture<?>[] me = new ScheduledFuture<?>[1];
        me[0] = exec.schedule(() -> {
            timers.remove(me[0]);
            r.run();
        }, ms, TimeUnit.MILLISECONDS);
        timers.add(me[0]);
        return me[0];
    }

    private void cancel(ScheduledFuture<?> f) {
        if (f == null) return;
        f.cancel(false);
        timers.remove(f);
    }

    private void stopTimers() {
        for (ScheduledFuture<?> f : timers) f.cancel(false);
        timers.clear();
        round = lost = null;
    }
}
