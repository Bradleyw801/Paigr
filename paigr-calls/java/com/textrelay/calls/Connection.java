package com.textrelay.calls;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.function.Consumer;

/** One device's connection within a call, as the two apps' call logic sees it: Leg, or a stand-in in the tests. */
public interface Connection {
    enum State {
        /** Not connected yet. */
        CONNECTING,
        CONNECTED,
        /** Nothing has come through for a few seconds; it may yet. */
        SHAKY,
        /** Gave up: only a fresh round (restart) brings it back. */
        LOST,
        CLOSED
    }

    interface Events {
        /** This side's description, to send to the other: "offer" or "answer", and which round it belongs to. */
        void onLocal(Connection c, String type, int round, String sdp);

        /** More ways to reach this phone, found since. */
        void onCandidates(Connection c, int round, JSONArray candidates);

        void onState(Connection c, State state);

        /** Something the other phone said over the connection. */
        void onMessage(Connection c, JSONObject message);

        /** The channel is open: send() works from here on. */
        void onOpen(Connection c);

        /** The other phone closed its end: nothing more comes this way, and waiting for it is no use. */
        void onClosed(Connection c);
    }

    String id();

    State state();

    /** Whether the two can talk over it. */
    boolean isOpen();

    /** The device's side: describes itself and starts looking for a way through. */
    void offer();

    /** The device's side, after the connection was lost or the network changed: another round. */
    void restart();

    /** The relay phone's side: the device's offer, answered. */
    void accept(int round, String sdp);

    /** The device's side: what the relay phone answered. */
    void answered(int round, String sdp);

    /** More ways to reach the other phone. */
    void candidates(int round, JSONArray list);

    /** Sends this phone's sound and lets the other's be heard, or stops both. */
    void setSound(boolean on);

    /** Silence toward the other phone, with everything still connected. */
    void setMuted(boolean muted);

    /** Says something to the other phone. False when the channel isn't open. */
    boolean send(JSONObject message);

    /** How the connection is doing: round trip (rtt), what got lost, and whether it goes through a relay server (route). */
    void stats(Consumer<JSONObject> then);

    void close();
}
