package com.textrelay.texts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads the inbox the same way the web app does: everything that reached the server since the last check, in the
 * order it arrived, so a text that arrives late (the relay phone was offline) is still announced. The first check
 * only learns where "now" is, so old messages are never announced. The doorbell (a websocket the server rings) makes
 * checks immediate; the interval is only the safety net.
 */
final class Sync {
    interface Listener {
        /** New incoming messages, in arrival order. Never called with an empty list. */
        void onIncoming(List<JSONObject> messages);

        /** The relay phone's state changed: silent for too long, or back again. */
        void onRelayState(boolean online, long lastSeen);

        /**
         * How many unread messages the inbox holds for the conversations this check heard about (a text came in, or
         * the conversation was read somewhere: on the relay phone, on the page, on another device).
         */
        default void onUnread(java.util.Map<String, Integer> unread) {
        }

        /** Calls that ended since the last check, and up to when the list of calls has been looked at (0: no news of that). */
        default void onCalls(List<CallList.Entry> ended, long seen) {
        }
    }

    static final int FAST_SECONDS = 8;
    static final int SLOW_SECONDS = 20;
    /** With the doorbell connected, a check this often is only insurance against a missed ring. */
    static final int CONNECTED_SECONDS = 60;
    static final long FAST_WINDOW_MS = 5 * 60_000;
    static final long RELAY_OFFLINE_MS = 10 * 60_000;

    private final Prefs prefs;
    private final Listener listener;
    /** True while the app's screen is open; the app syncs itself then, so the service only keeps its place. */
    volatile boolean screenOpen;
    /** The conversation on screen while it is open: a text in it is seen as it arrives, so it isn't announced. */
    volatile String openConv;
    volatile boolean doorbellConnected;
    /** The private inbox, when this phone is in one: what it announces is opened with its key. */
    volatile Link link;
    private Boolean relayOnline;   // null until the first check

    Sync(Prefs prefs, Listener listener) {
        this.prefs = prefs;
        this.listener = listener;
    }

    /** One check against the server. Returns the number of seconds to wait before the next one. */
    int checkOnce(Hedy hedy) throws IOException {
        String feed = prefs.feed();
        if (feed == null) {
            JSONObject inbox = hedy.get("/api/inbox");
            String start = inbox.optString("feed", "");
            if (!start.startsWith("f:")) throw new Hedy.ApiException(502, "the inbox did not say where its log starts");
            // The log is re-read a little before any cursor; what that turns up now is history, not news.
            JSONObject r = read(hedy, start, null, null);
            ended.clear();
            relayState(r != null ? r.optJSONObject("relay") : inbox.optJSONObject("relay"));
            return interval();
        }
        List<JSONObject> incoming = new ArrayList<>();
        java.util.Map<String, Integer> unread = new java.util.HashMap<>();
        ended.clear();
        callsSeen = 0;
        JSONObject r = read(hedy, feed, incoming, unread);
        if (!ended.isEmpty() || callsSeen > 0) listener.onCalls(new ArrayList<>(ended), callsSeen);
        // Read somewhere already by the time this phone heard of it: nothing to announce.
        incoming.removeIf(m -> Integer.valueOf(0).equals(unread.get(m.optString("conv", ""))));
        // A Filtered conversation (Messages' spam folder on the relay phone, or the owner's filing): nothing to announce
        // either, and its count stays out of the badge.
        incoming.removeIf(m -> filtered.contains(m.optString("conv", "")));
        for (String conv : filtered) if (unread.containsKey(conv)) unread.put(conv, 0);
        // With the app open, a text in the conversation on screen is being read as it arrives; one in any other
        // conversation is announced like any other, so it isn't missed because the list happened to be open.
        if (screenOpen) {
            String open = openConv;
            if (open != null) incoming.removeIf(m -> open.equals(m.optString("conv", "")));
        }
        if (!unread.isEmpty()) listener.onUnread(unread);   // first, so what's announced counts as the inbox does
        if (!incoming.isEmpty()) listener.onIncoming(incoming);
        if (r != null) relayState(r.optJSONObject("relay"));
        return interval();
    }

    /** What the last read heard of calls. */
    private final List<CallList.Entry> ended = new ArrayList<>();
    private long callsSeen;

    private void readCalls(JSONArray calls) {
        Link l = link;
        if (calls == null || l == null) return;
        Opener o = new Opener(l);
        for (int i = 0; i < calls.length(); i++) {
            JSONObject c = calls.optJSONObject(i);
            if (c == null) continue;
            if ("calls-seen".equals(c.optString("k"))) callsSeen = Math.max(callsSeen, c.optLong("seenAt", 0));
            else if ("calls-cleared".equals(c.optString("k"))) callsSeen = Math.max(callsSeen, c.optLong("upTo", 0));
            CallList.Entry e = o.openCall(c);
            if (e != null && prefs.newCall(e.k)) ended.add(e);
        }
    }

    /** Conversations the last read heard were under Filtered. */
    private final java.util.Set<String> filtered = new java.util.HashSet<>();

    /** Reads the log from the cursor until it is caught up, collecting incoming messages not seen before. */
    private JSONObject read(Hedy hedy, String cursor, List<JSONObject> incoming, java.util.Map<String, Integer> unread) throws IOException {
        JSONObject r = null;
        String at = cursor;
        filtered.clear();
        for (int round = 0; round < 10; round++) {
            r = hedy.get("/api/sync?feed=" + encode(at));
            if (r.optBoolean("reset", false)) {
                // Away longer than the inbox keeps its log: start from now; the app shows the rest when opened.
                String now = r.optString("cursor", "");
                if (now.startsWith("f:")) at = now;
                break;
            }
            readCalls(r.optJSONArray("calls"));
            JSONArray items = r.optJSONArray("items");
            // Each conversation's merge records, so a message sealed before two conversations became one still opens.
            java.util.Map<String, JSONArray> merged = new java.util.HashMap<>();
            JSONArray convs = r.optJSONArray("convs");
            for (int i = 0; convs != null && i < convs.length(); i++) {
                JSONObject c = convs.optJSONObject(i);
                if (c != null && c.optJSONArray("merged") != null) merged.put(c.optString("conv"), c.optJSONArray("merged"));
                if (c != null && unread != null && c.opt("conv") instanceof String && c.opt("unread") instanceof Number) {
                    unread.put(c.optString("conv"), Math.max(0, c.optInt("unread")));   // a later round's is newer
                }
                if (c != null && c.opt("conv") instanceof String) {
                    if (Boolean.TRUE.equals(c.opt("filtered"))) filtered.add(c.optString("conv"));
                    else filtered.remove(c.optString("conv"));
                }
            }
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject m = items.optJSONObject(i);
                    // Only news: not replies, not messages already read on the relay phone, not old history it brought in.
                    if (m == null || !"in".equals(m.optString("dir")) || m.optBoolean("read") || m.optBoolean("history")) continue;
                    String k = m.optString("k", "");
                    if (!Prefs.isMessageKey(k)) continue;   // not a key the inbox gives a message
                    Link l = link;
                    // A private inbox's message is only ever shown as it opens here: one with nothing sealed (or that
                    // doesn't open as its conversation's) says "New message", never what the server wrote. The first
                    // version's inbox (no link) sends plain records.
                    JSONObject shown = l != null ? l.openMessage(m, merged.get(m.optString("conv"))) : m;
                    // Announced once per key, and once per message: the same message filed again under a new key, or
                    // sealed again (a resync), is an old text, not a new one, and so is one sealed before what this
                    // phone still remembers.
                    String e = m.optString("e", "");
                    boolean opened = l != null && !shown.optBoolean("unchecked");
                    String id = shown.optString("sealedId", "");
                    if (opened && id.isEmpty() && e.length() >= 22) id = "e:" + e.substring(e.length() - 22);
                    if (prefs.markSeen(k, opened && !id.isEmpty() ? id : null, opened ? shown.optLong("sealedAt", 0) : 0)
                            && incoming != null) {
                        incoming.add(shown);
                    }
                }
            }
            String next = r.optString("cursor", "");
            if (next.startsWith("f:")) at = next;
            if (!r.optBoolean("more", false)) break;
        }
        prefs.setFeed(at);
        return r;
    }

    private void relayState(JSONObject relay) {
        if (relay == null) return;
        long lastSeen = relay.optLong("lastSeen", 0);
        if (lastSeen == 0) return;
        boolean online = System.currentTimeMillis() - lastSeen < RELAY_OFFLINE_MS;
        if (relayOnline != null && relayOnline == online) return;
        boolean first = relayOnline == null;
        relayOnline = online;
        if (first && online) return;   // nothing to say when all is well at startup
        listener.onRelayState(online, lastSeen);
    }

    int interval() {
        if (doorbellConnected) return CONNECTED_SECONDS;
        if (screenOpen) return SLOW_SECONDS;
        return System.currentTimeMillis() - prefs.lastUsed() < FAST_WINDOW_MS ? FAST_SECONDS : SLOW_SECONDS;
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }
}
