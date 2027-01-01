package com.textrelay.relay;

import com.textrelay.calls.Connection;
import com.textrelay.calls.Wire;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The relay phone's side of calls: puts the calls on its SIM through to the devices of its inbox (PROTOCOL.md, Calls).
 *
 * <p>An incoming call rings every device; each connects while it rings, so the first to answer is heard at once. Only
 * then is the call answered on the SIM: unanswered, it goes to voicemail as it always has. A device's own call is
 * placed once that device is connected, which only the device that asked can be: a request the server held back or
 * sent twice dials nothing.
 *
 * <p>Everything here runs on the one thread it is given. What it drives is behind three interfaces: the SIM's calls
 * (Line), their sound (Sound), and the devices (Air).
 */
final class Switchboard {
    /** The phone's own calls. */
    interface Line {
        void answer(String call);

        void decline(String call);

        void hangUp(String call);

        void hold(String call, boolean on);

        /** Presses a key on the call's keypad: 0 to 9, * or #. */
        void tone(String call, char key);

        /** Makes one call of the one talking and the one on hold. */
        void merge(String call);

        /** Starts a call (sim: 1 or 2, or 0 for the phone's own choice). What's in the way, as a code, or null. */
        String place(String call, String number, int sim);

        boolean emergency(String number);
    }

    /** The sound of whatever call the line is in. */
    interface Sound {
        void open();

        void close();

        /** Whether someone is on the line: from then on, silence means the sound isn't getting through. */
        void live(boolean on);

        /** Tries another way to the call's sound: the person hears nothing, or isn't heard. */
        void retry();

        /** "" with no call, "opening", "ok", or "none" when this phone gave no way to it. */
        String state();

        /** Whether anything has come down the line yet: a ringing tone, a voice. */
        boolean heard();
    }

    /** The devices, through the inbox. */
    interface Air {
        /** Says something to every device; `ring` when it's a call coming in. */
        void say(String call, JSONObject signal, boolean ring);

        /** A connection for a device's leg, or null when there can't be one just now. */
        void connection(String leg, Connection.Events events, Consumer<Connection> then);

        /** A call is over: its line in the list of calls. */
        void finished(String call, JSONObject entry);

        /** The number behind one of the inbox's conversations, as a device names it, or null. */
        String numberOf(String conversation);

        /** What to call a number: { name, conv }, either left out when unknown. */
        JSONObject who(String number);
    }

    /** A call on the SIM. */
    private static final class Cell {
        final String id;
        boolean out;
        /** "ringing", "dialing", "active", "held", "joined" (one of several in a conference, which is a line of its own) or "ended". */
        String state = "";
        String why = "";
        String number = "", name = "", conv = "";
        int sim;
        final long startedAt = System.currentTimeMillis();
        long answeredAt;
        /** Who took it or placed it: a device, or nobody's device (someone at the phone itself). */
        boolean device;
        boolean declined;
        /** The devices were told it's coming in. */
        boolean rang;
        /** Android was asked to end it, which takes it a moment. */
        boolean ending;

        Cell(String id) {
            this.id = id;
        }

        boolean live() {
            return "active".equals(state) || "held".equals(state) || "dialing".equals(state);
        }

        boolean ringing() {
            return "ringing".equals(state);
        }
    }

    /** A device taking part: connected while it rings, or for a call of its own. */
    private static final class Party {
        final String leg, call;
        /** "ring", "dial" or "join". */
        final String want;
        String number = "";
        int sim;
        Connection c;
        boolean opened;
        /** What the device said before its connection was made here. */
        final List<JSONObject> early = new ArrayList<>();
        ScheduledFuture<?> limit;
        /** How often its call waited for the one before it to be over. */
        int waits;

        Party(String leg, String call, String want) {
            this.leg = leg;
            this.call = call;
            this.want = want;
        }
    }

    /** As many devices as an inbox has, and a browser tab or two. */
    static final int MAX_PARTIES = 12;
    /** How long a device has to get through before its call is given up. */
    static final long CONNECT_MS = 25_000;
    /** How long a call waits for the device that lost its connection to come back. */
    static final long LOST_MS = 35_000;
    /** And for the last words of one that closed its connection: they can take the way through the inbox. */
    static final long CLOSED_MS = 3_000;
    /** How long Android has to start a call it was asked for. */
    static final long PLACE_MS = 15_000;
    /** Long enough for the last words to get there before the connection closes. */
    static final long LINGER_MS = 600;
    /** Called again right after hanging up: the line has this long, in steps, to be free. */
    private static final long STEP_MS = 150;
    private static final int STEPS = 30;

    private final ScheduledExecutorService exec;
    private final Line line;
    private final Sound sound;
    private final Air air;
    private final Map<String, Cell> cells = new LinkedHashMap<>();
    private final Map<String, Party> parties = new HashMap<>();
    /** The device that has the call. */
    private Party owner;
    /** A call a device asked for that Android hasn't shown yet, and when that is given up. */
    private volatile String placing;
    /** The device that asked for it has hung up already: it's ended as soon as Android shows it. */
    private boolean unwanted;
    private ScheduledFuture<?> placeLimit;
    private ScheduledFuture<?> lostLimit;
    private boolean on;

    Switchboard(ScheduledExecutorService exec, Line line, Sound sound, Air air) {
        this.exec = exec;
        this.line = line;
        this.sound = sound;
        this.air = air;
    }

    /** Whether devices get this phone's calls at all. Switched off, a call in progress goes on. */
    void setOn(boolean on) {
        this.on = on;
    }

    boolean busy() {
        return owner != null || !cells.isEmpty();
    }

    // ------------------------------------------------------------------ the line

    /** The call this phone is being asked to place, when a new outgoing call is that one; null when it's none of ours. */
    String placing() {
        return placing;
    }

    /** A call on the SIM is new, or something about it changed. */
    void line(String id, String state, boolean out, String number, String name, int sim) {
        Cell c = cells.get(id);
        boolean fresh = c == null;
        if (fresh) cells.put(id, c = new Cell(id));
        String was = c.state;
        c.out = out;
        c.sim = sim;
        if (!number.isEmpty() && !number.equals(c.number)) {
            c.number = number;
            JSONObject who = air.who(number);
            c.name = who.optString("name", "");
            c.conv = who.optString("conv", "");
        }
        if (c.name.isEmpty()) c.name = name;
        c.state = state;
        if ("active".equals(state) && c.answeredAt == 0) c.answeredAt = System.currentTimeMillis();

        if (id.equals(placing)) {
            boolean no = unwanted || owner == null;   // the device gave up before Android got this far
            placed();
            c.device = true;
            if (no) {
                hangUp(c);
                return;
            }
        }
        if (c.ringing() && !was.equals(state)) rings(c);
        else if ("active".equals(state) && "ringing".equals(was) && !c.device) takenAtHome(c);
        if (owner != null) {
            if (c.live()) sound.open();
            sound.live(any("active"));
            tell();
        } else {
            for (Party p : parties.values()) if (p.opened && p.call.equals(id)) p.c.send(snapshot());
        }
    }

    /** A call is over. `why`: "remote", "local", "busy", "missed", "declined" or "failed". */
    void over(String id, String why) {
        Cell c = cells.remove(id);
        if (c == null) return;
        boolean wasRinging = c.ringing();
        c.state = "ended";
        c.why = why;
        if (wasRinging && owner == null) {
            stop(c, c.declined ? "declined" : "missed");
        }
        if (owner != null) {
            owner.c.send(snapshot(c));
            // With nothing left but a call that's still coming in, the device is done, and that one rings like any other.
            if (placing == null && onlyRinging()) end("over");
            else if (any("held") && !any("active") && !any("dialing") && !wasRinging) {
                // the one that waited takes its place
                for (Cell x : cells.values()) if ("held".equals(x.state)) line.hold(x.id, false);
            }
        }
        if (owner == null) sound.close();
        else sound.live(any("active"));
        air.finished(c.id, entry(c));
        if (owner == null) for (Cell x : new ArrayList<>(cells.values())) if (x.ringing() && !x.rang) rings(x);
    }

    /** Every call there is, if any, is coming in and hasn't been taken. */
    private boolean onlyRinging() {
        for (Cell c : cells.values()) if (!c.ringing() || c.device) return false;
        return true;
    }

    private boolean any(String state) {
        for (Cell c : cells.values()) if (state.equals(c.state)) return true;
        return false;
    }

    /** What the list of calls keeps about one. */
    private static JSONObject entry(Cell c) {
        long secs = c.answeredAt > 0 ? Math.max(0, (System.currentTimeMillis() - c.answeredAt) / 1000) : 0;
        String how;
        if (c.answeredAt > 0) how = "answered";
        else if (c.out) how = "busy".equals(c.why) ? "busy" : "failed".equals(c.why) ? "failed" : "noanswer";
        else how = c.declined || "declined".equals(c.why) ? "declined" : "missed";
        return Wire.obj("num", c.number, "name", c.name, "conv", c.conv.isEmpty() ? null : c.conv, "out", c.out, "ts", c.startedAt,
                "secs", secs, "how", how, "home", c.device || c.answeredAt == 0 && !c.out ? null : true, "sim", c.sim > 0 ? c.sim : null);
    }

    private void rings(Cell c) {
        if (owner != null) return;   // in a call already: that device is told a second one is there (tell)
        if (!on) return;
        for (Cell x : cells.values()) if (x != c && x.live()) return;   // somebody is on the phone itself
        c.rang = true;
        air.say(c.id, Wire.obj("t", "ring", "num", c.number, "name", c.name, "conv", c.conv.isEmpty() ? null : c.conv,
                "sim", c.sim > 0 ? c.sim : null, "ts", c.startedAt), true);
    }

    /** Someone at the phone itself answered: the devices stop ringing. */
    private void takenAtHome(Cell c) {
        if (owner == null) stop(c, "home");
    }

    /** No more ringing for this call, on any device but the one that has it. */
    private void stop(Cell c, String why) {
        if (on || !parties.isEmpty()) air.say(c.id, Wire.obj("t", "stop", "why", why, "leg", owner != null ? owner.leg : null), false);
        for (Party p : new ArrayList<>(parties.values())) if (p != owner && p.call.equals(c.id)) dismiss(p, why);
    }

    // ------------------------------------------------------------------ the devices

    /** Something a device said through the inbox, opened with the inbox's key as this call's. */
    void heard(String call, JSONObject s) {
        String t = s.optString("t", "");
        if ("decline".equals(t)) {
            Cell c = cells.get(call);
            if (c != null && c.ringing() && owner == null) decline(c);
            return;
        }
        String leg = s.optString("leg", "");
        if (!Wire.isLeg(leg)) return;
        Party p = parties.get(leg);
        if ("offer".equals(t) && p == null) {
            if (s.optInt("i", 1) > 1) {
                // A connection there was, and is no more: nothing it began with begins again, least of all a call.
                refuse(new Party(leg, call, ""), "over");
                return;
            }
            p = admit(call, leg, s);
            if (p == null) return;
        }
        if (p == null) {
            if ("cand".equals(t)) {   // a long offer is fetched, and its short follow-up can get here first
                List<JSONObject> early = strays.get(leg);
                if (early == null) strays.put(leg, early = new ArrayList<>());
                if (early.size() < 10) early.add(s);
            }
            return;
        }
        if (!p.call.equals(call)) return;
        if (p.c == null) p.early.add(s);
        else apply(p, s);
        List<JSONObject> early = strays.remove(leg);
        if (early != null) for (JSONObject e : early) heard(call, e);
    }

    /** Ways to reach devices whose offer isn't here yet, by leg. */
    private final Map<String, List<JSONObject>> strays = new LinkedHashMap<String, List<JSONObject>>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, List<JSONObject>> e) {
            return size() > 16;
        }
    };

    private void apply(Party p, JSONObject s) {
        switch (s.optString("t", "")) {
            case "offer": p.c.accept(s.optInt("i", 1), s.optString("sdp", "")); break;
            case "cand": p.c.candidates(s.optInt("i", 1), s.optJSONArray("c")); break;
            case "bye": left(p); break;
            default: break;
        }
    }

    /** A device wants in: to ring along, to call someone, or to take up a call it lost. Null when it can't. */
    private Party admit(String call, String leg, JSONObject s) {
        String want = s.optString("for", "");
        String no = null;
        Party p = new Party(leg, call, want);
        Cell c = cells.get(call);
        if (parties.size() >= MAX_PARTIES) no = "busy";
        else if ("ring".equals(want)) {
            if (c == null || !c.ringing()) no = "over";
        } else if ("join".equals(want)) {
            if (c == null || !c.live()) no = "over";
        } else if ("dial".equals(want)) {
            String conv = s.optString("conv", "");
            p.number = number(s.optString("num", ""));
            if (p.number.isEmpty() && !conv.isEmpty()) {
                String found = air.numberOf(conv);
                p.number = found == null ? "" : number(found);
            }
            p.sim = s.optInt("sim", 0);
            if (!on) no = "off";
            else if (p.number.isEmpty()) no = "number";
            else if (line.emergency(p.number)) no = "emergency";
            else if (inTheWay()) no = "busy";
        } else {
            no = "over";
        }
        if (no != null) {
            refuse(p, no);
            return null;
        }
        parties.put(leg, p);
        p.limit = later(() -> {
            if (parties.get(leg) == p && !p.opened) {
                refuse(p, "unreachable");
                drop(p);
            }
        }, CONNECT_MS);
        air.connection(leg, events, made -> {
            if (parties.get(leg) != p) {   // it left while the connection was being made
                if (made != null) made.close();
                return;
            }
            if (made == null) {
                refuse(p, "unreachable");
                drop(p);
                return;
            }
            p.c = made;
            for (JSONObject e : new ArrayList<>(p.early)) if (parties.get(leg) == p) apply(p, e);
            p.early.clear();
        });
        return p;
    }

    /** Digits, and what people put between them, as the line dials it; "voicemail" stays as it is. */
    static String number(String raw) {
        if ("voicemail".equals(raw)) return raw;
        String n = raw == null ? "" : raw.replaceAll("[^0-9*#+,;]", "");
        return n.length() > 60 || !n.matches("\\+?[0-9*#,;]+") ? "" : n;
    }

    private void refuse(Party p, String why) {
        air.say(p.call, Wire.obj("t", "no", "leg", p.leg, "why", why), false);
    }

    private final Connection.Events events = new Connection.Events() {
        @Override
        public void onLocal(Connection c, String type, int round, String sdp) {
            Party p = parties.get(c.id());
            if (p != null) air.say(p.call, Wire.obj("t", type, "leg", p.leg, "i", round, "sdp", sdp), false);
        }

        @Override
        public void onCandidates(Connection c, int round, JSONArray list) {
            Party p = parties.get(c.id());
            if (p != null) air.say(p.call, Wire.obj("t", "cand", "leg", p.leg, "i", round, "c", list), false);
        }

        @Override
        public void onState(Connection c, Connection.State state) {
            Party p = parties.get(c.id());
            if (p == null) return;
            boolean lost = state == Connection.State.SHAKY || state == Connection.State.LOST;
            if (p == owner) {
                if (!lost) {
                    cancel(lostLimit);
                    lostLimit = null;
                } else if (lostLimit == null) {
                    lostLimit = later(() -> {
                        lostLimit = null;
                        if (owner == p) left(p);
                    }, LOST_MS);
                }
            } else if (state == Connection.State.LOST && p.opened) {
                drop(p);   // a ringing device that dropped off offers again by itself
            }
        }

        @Override
        public void onClosed(Connection c) {
            Party p = parties.get(c.id());
            if (p == null) return;
            if (p != owner) drop(p);
            else later(() -> {
                if (owner == p) left(p);
            }, CLOSED_MS);
        }

        @Override
        public void onOpen(Connection c) {
            Party p = parties.get(c.id());
            if (p == null || p.opened) return;
            p.opened = true;
            cancel(p.limit);
            if ("dial".equals(p.want)) dial(p);
            else if ("join".equals(p.want)) join(p);
            else p.c.send(snapshot());
        }

        @Override
        public void onMessage(Connection c, JSONObject m) {
            Party p = parties.get(c.id());
            if (p != null) asked(p, m);
        }
    };

    /** What a connected device asks for. */
    private void asked(Party p, JSONObject m) {
        String t = m.optString("t", "");
        Cell c = cells.get(m.optString("id", ""));
        if ("take".equals(t)) {
            if (c == null) c = first("ringing");
            take(p, c);
            return;
        }
        if ("decline".equals(t)) {
            if (c == null) c = first("ringing");
            if (c != null && c.ringing() && (owner == null || owner == p)) decline(c);
            return;
        }
        if (p != owner) return;   // the rest is for the device in the call
        switch (t) {
            case "hang":
                if (c == null && cells.isEmpty()) left(p);   // not placed yet
                else if (c == null) hangUpAll();
                else hangUp(c);
                break;
            case "tone": {
                Cell to = c != null ? c : first("active");
                if (to == null) to = first("dialing");
                String keys = m.optString("d", "");
                for (int i = 0; to != null && i < keys.length() && i < 40; i++) {
                    if ("0123456789*#".indexOf(keys.charAt(i)) >= 0) line.tone(to.id, keys.charAt(i));
                }
                break;
            }
            case "hold": {
                Cell to = c != null ? c : first(m.optBoolean("on", true) ? "active" : "held");
                if (to != null) line.hold(to.id, m.optBoolean("on", true));
                break;
            }
            case "merge": {
                Cell to = first("active");
                if (to != null) line.merge(to.id);
                break;
            }
            case "call": another(p, m); break;
            case "sound": sound.retry(); break;
            case "state": tell(); break;
            default: break;
        }
    }

    /** The device in the call wants someone else on the line too: Android puts the one talking on hold and calls. */
    private void another(Party p, JSONObject m) {
        String id = m.optString("id", ""), conv = m.optString("conv", ""), n = number(m.optString("num", ""));
        if (n.isEmpty() && !conv.isEmpty()) {
            String found = air.numberOf(conv);
            n = found == null ? "" : number(found);
        }
        int there = 0;
        for (Cell c : cells.values()) if (!"joined".equals(c.state)) there++;
        String no = !Wire.isCall(id) || cells.containsKey(id) ? "failed" : n.isEmpty() ? "number" : line.emergency(n) ? "emergency"
                : placing != null || there != 1 ? "busy" : null;
        if (no == null) {
            no = place(id, n, m.optInt("sim", 0), () -> {
                if (owner == p) p.c.send(Wire.obj("t", "cant", "why", "failed"));
            });
        }
        if (no != null) p.c.send(Wire.obj("t", "cant", "why", no));
    }

    /** Has Android call a number. What's in the way, as a code, or null; `never` runs when it says yes and no call comes of it. */
    private String place(String id, String n, int sim, Runnable never) {
        placing = id;
        String no = line.place(id, n, sim);
        if (no != null) placed();
        else if (id.equals(placing)) placeLimit = later(() -> {
            placed();
            never.run();
        }, PLACE_MS);
        return no;
    }

    private void placed() {
        placing = null;
        unwanted = false;
        cancel(placeLimit);
        placeLimit = null;
    }

    private void hangUp(Cell c) {
        c.ending = true;
        line.hangUp(c.id);
    }

    /** Whether something other than a call that's just ending keeps a new one from being made. */
    private boolean inTheWay() {
        if (placing != null && !unwanted) return true;
        for (Cell c : cells.values()) if (!c.ending) return true;
        return false;
    }

    private Cell first(String state) {
        for (Cell c : cells.values()) if (state.equals(c.state)) return c;
        return null;
    }

    private void decline(Cell c) {
        c.declined = true;
        line.decline(c.id);
    }

    /** The first device to answer has the call; the others are told. */
    private void take(Party p, Cell c) {
        if (c == null || !c.ringing()) {
            p.c.send(snapshot());
            if (p != owner) dismiss(p, c == null ? "over" : "answered");
            return;
        }
        if (owner != null && owner != p) {
            dismiss(p, "answered");
            return;
        }
        boolean second = owner == p;
        own(p);
        c.device = true;
        line.answer(c.id);
        if (!second) stop(c, "answered");
    }

    private void own(Party p) {
        if (owner != p) disown(owner);
        owner = p;
        p.c.setSound(true);
    }

    /** The device that had the call has it no more, and nothing waits for it to come back. */
    private void disown(Party p) {
        if (p == null || owner != p) return;
        owner = null;
        cancel(lostLimit);
        lostLimit = null;
    }

    /** A device's own call, now that it's connected. */
    private void dial(Party p) {
        if (on && (busy() || placing != null) && !inTheWay() && p.waits++ < STEPS) {
            later(() -> {
                if (parties.get(p.leg) == p) dial(p);
            }, STEP_MS);
            return;
        }
        if (busy() || placing != null || !on) {
            dismiss(p, on ? "busy" : "off");
            return;
        }
        own(p);
        String no = place(p.call, p.number, p.sim, () -> {
            if (owner == p && cells.isEmpty()) end("failed");
        });
        if (no != null) end(no);
    }

    /** A device back for the call it was in, or taking it over from another. */
    private void join(Party p) {
        Cell c = cells.get(p.call);
        if (c == null || !c.live()) {
            dismiss(p, "over");
            return;
        }
        Party before = owner;
        own(p);
        c.device = true;
        if (before != null && before != p) dismiss(before, "moved");
        sound.open();
        sound.live(any("active"));
        tell();
    }

    /** A device hung up, or its connection is gone for good: what it was in ends with it. */
    private void left(Party p) {
        if (p != owner) {
            drop(p);
            return;
        }
        if (placing != null) unwanted = true;
        drop(p);
        if (!hangUpAll()) sound.close();
    }

    /** Ends every call this phone is in, and one a device has just answered; one that only rings goes on ringing. */
    private boolean hangUpAll() {
        List<Cell> end = new ArrayList<>();
        for (Cell c : cells.values()) if (c.live() || c.device && c.ringing()) end.add(c);
        // Those in a conference end with it; on their own only while it hasn't shown itself yet.
        if (end.isEmpty()) for (Cell c : cells.values()) if ("joined".equals(c.state)) end.add(c);
        for (Cell c : end) hangUp(c);
        return !end.isEmpty();
    }

    /** The device's call is over: told why, then let go. */
    private void end(String why) {
        Party p = owner;
        if (p != null) dismiss(p, why);
    }

    /** Tells a device it's done here, and closes its connection once the word had time to arrive. */
    private void dismiss(Party p, String why) {
        disown(p);
        parties.remove(p.leg);
        cancel(p.limit);
        if (p.c == null) return;
        p.c.setSound(false);
        boolean told = p.c.send(Wire.obj("t", "gone", "why", why));
        // Over a connection that's struggling it may never get there: through the inbox as well.
        if (!told || p.c.state() != Connection.State.CONNECTED) refuse(p, why);
        later(p.c::close, LINGER_MS);
    }

    private void drop(Party p) {
        disown(p);
        parties.remove(p.leg);
        cancel(p.limit);
        if (p.c != null) p.c.close();
    }

    // ------------------------------------------------------------------ what the device in the call sees

    /** Tells the device in the call how things stand: the whole of it every time. */
    void tell() {
        if (owner != null && owner.opened) owner.c.send(snapshot());
    }

    private JSONObject snapshot() {
        return snapshot(null);
    }

    private JSONObject snapshot(Cell ended) {
        JSONArray list = new JSONArray();
        for (Cell c : cells.values()) list.put(about(c));
        if (ended != null) list.put(about(ended));
        return Wire.obj("t", "state", "calls", list, "sound", sound.state(), "heard", sound.heard());
    }

    private static JSONObject about(Cell c) {
        return Wire.obj("id", c.id, "state", c.state, "out", c.out, "num", c.number, "name", c.name, "conv", c.conv.isEmpty() ? null : c.conv,
                "sim", c.sim > 0 ? c.sim : null, "secs", c.answeredAt > 0 ? (System.currentTimeMillis() - c.answeredAt) / 1000 : null,
                "why", c.why.isEmpty() ? null : c.why);
    }

    // ------------------------------------------------------------------ time

    private ScheduledFuture<?> later(Runnable r, long ms) {
        return exec.schedule(r, ms, TimeUnit.MILLISECONDS);
    }

    private static void cancel(ScheduledFuture<?> f) {
        if (f != null) f.cancel(false);
    }

    /** Tests and the screen: who has the call, and how many devices are connected. */
    String ownerLeg() {
        return owner == null ? null : owner.leg;
    }

    int partyCount() {
        return parties.size();
    }
}
