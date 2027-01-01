package com.textrelay.texts;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The relay phone's calls, newest first, as the Calls screen lists them: each opened here, kept on disk as the inbox
 * sent it, and the same on every device. All of it on the main thread.
 */
final class CallList {
    static final class Entry {
        /** The inbox's key for it, which begins with when it was. */
        String k = "";
        String num = "", name = "", conv = "";
        /** "answered", "missed", "declined", "noanswer", "busy" or "failed". */
        String how = "";
        boolean out;
        /** Taken or made at the relay phone itself. */
        boolean home;
        long ts, secs;
        int sim;

        boolean missed() {
            return !out && "missed".equals(how);
        }

        /** Who it was with, however the number is written; "" for a private number. */
        String who() {
            return !num.isEmpty() ? Numbers.key(num) : conv;
        }
    }

    private static final int KEEP = 400;

    private final Inbox inbox;
    final List<Entry> items = new ArrayList<>();
    /** Missed calls up to then have been looked at, on one device or another. */
    long seen;
    /** There are older ones at the inbox. */
    boolean more;
    boolean loaded;
    private boolean loading;

    CallList(Inbox inbox) {
        this.inbox = inbox;
    }

    void clear() {
        items.clear();
        seen = 0;
        more = loaded = loading = false;
    }

    /** Missed calls nobody has looked at. */
    int missed() {
        int n = 0;
        for (Entry e : items) if (e.missed() && e.ts > seen) n++;
        return n;
    }

    /** The newest page: what the disk has at once, then the inbox's. */
    void load() {
        if (inbox.link == null || loading) return;
        loading = true;
        Link at = inbox.link;
        Opener o = inbox.open;
        if (!loaded) inbox.fromDisk(inbox.callsFile(), at, saved -> {
            if (!loaded && items.isEmpty()) show(open(o, saved), false);
        });
        inbox.run(() -> {
            JSONObject raw = new Hedy(at).get("/v2/calls");
            return new Object[] { raw, open(o, raw) };
        }, r -> {
            loading = false;
            loaded = true;
            show((Page) r[1], false);
            inbox.toDisk(inbox.callsFile(), at, (JSONObject) r[0]);
        }, e -> loading = false);
    }

    void loadOlder() {
        if (inbox.link == null || loading || !more || items.isEmpty()) return;
        loading = true;
        Link at = inbox.link;
        Opener o = inbox.open;
        String before = items.get(items.size() - 1).k;
        inbox.run(() -> open(o, new Hedy(at).get("/v2/calls?before=" + Inbox.enc(before))), p -> {
            loading = false;
            show(p, true);
        }, e -> loading = false);
    }

    private static final class Page {
        final List<Entry> items = new ArrayList<>();
        long seen;
        boolean more;
    }

    private static Page open(Opener o, JSONObject raw) {
        Page p = new Page();
        JSONArray list = raw.optJSONArray("items");
        for (int i = 0; list != null && i < list.length(); i++) {
            Entry e = o.openCall(list.optJSONObject(i));
            if (e != null) p.items.add(e);
        }
        p.seen = raw.optLong("seen", 0);
        p.more = raw.optBoolean("more", false);
        return p;
    }

    private void show(Page p, boolean older) {
        if (!older) {
            items.clear();
            seen = Math.max(seen, p.seen);
        }
        for (Entry e : p.items) put(e);
        more = p.more;
        inbox.callsChanged();
    }

    /** In its place by key, once. */
    private boolean put(Entry e) {
        int i = 0;
        while (i < items.size() && items.get(i).k.compareTo(e.k) > 0) i++;
        if (i < items.size() && items.get(i).k.equals(e.k)) return false;
        items.add(i, e);
        while (items.size() > KEEP) {
            items.remove(items.size() - 1);
            more = true;
        }
        return true;
    }

    /** What the inbox's log says happened to the list since. */
    void apply(Opener o, List<JSONObject> news) {
        if (news.isEmpty()) return;
        for (JSONObject n : news) {
            String k = n.optString("k", "");
            if ("calls-seen".equals(k)) seen = Math.max(seen, n.optLong("seenAt", 0));
            else if ("calls-cleared".equals(k)) {
                long upTo = n.optLong("upTo", 0);
                items.removeIf(e -> e.ts <= upTo);
                more = false;
            } else if (n.optBoolean("gone", false)) items.removeIf(e -> e.k.equals(k));
            else {
                Entry e = o.openCall(n);
                if (e != null) put(e);
            }
        }
        inbox.callsChanged();
    }

    /** The list is on screen: missed calls are no news any more, here or on the other devices. */
    void look() {
        Link at = inbox.link;
        if (at == null) return;
        long newest = 0;
        for (Entry e : items) if (e.missed()) newest = Math.max(newest, e.ts);
        Calls.get(inbox.app).notes.missedSeen(Long.MAX_VALUE);
        if (newest <= seen) return;
        seen = newest;
        long upTo = newest;
        inbox.callsChanged();
        inbox.run(() -> new Hedy(at).post("/v2/calls/seen", new JSONObject().put("at", upTo)), r -> { }, e -> { });
    }

    void remove(List<Entry> which) {
        Link at = inbox.link;
        if (at == null) return;
        items.removeAll(which);
        inbox.callsChanged();
        inbox.run(() -> {
            for (Entry e : which) new Hedy(at).post("/v2/calls/clear", new JSONObject().put("k", e.k));
            return null;
        }, r -> { }, this::failed);
    }

    void removeAll() {
        Link at = inbox.link;
        if (at == null) return;
        items.clear();
        more = false;
        inbox.callsChanged();
        inbox.run(() -> new Hedy(at).post("/v2/calls/clear", new JSONObject().put("all", true)), r -> { }, this::failed);
    }

    private void failed(Exception e) {
        if (inbox.listener != null) inbox.listener.say(Inbox.words(e), 3_000);
        loaded = false;
        load();   // as the inbox still has it
    }

    /** JSON for the notification of missed calls (CallNotes.missed), from the entries that are. */
    static List<JSONObject> missedOf(List<Entry> list) {
        List<JSONObject> out = new ArrayList<>();
        for (Entry e : list) {
            if (!e.missed()) continue;
            try {
                out.add(new JSONObject().put("k", e.k).put("num", e.num).put("name", e.name).put("conv", e.conv).put("ts", e.ts));
            } catch (JSONException x) {
                throw new IllegalStateException(x);
            }
        }
        return out;
    }
}
