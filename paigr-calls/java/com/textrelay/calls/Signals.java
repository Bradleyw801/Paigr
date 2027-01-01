package com.textrelay.calls;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * What the two phones of a call say to set it up, by way of the inbox: sealed for that call, sent again when the
 * network drops one, and heard once however it arrives. And the connections made with those words.
 */
public final class Signals {
    private static final String TAG = "PaigrCalls";

    /** The inbox as this phone reaches it. */
    public interface Inbox {
        JSONObject get(String path) throws IOException;

        JSONObject post(String path, JSONObject body) throws IOException;

        String seal(JSONObject words, String aad);

        JSONObject open(String sealed, String aad) throws GeneralSecurityException;

        /** The inbox's own word for why it refused ("plan", "minutes"), "" for a refusal without one, null when asking again may help. */
        String refusal(IOException e);
    }

    private final ScheduledExecutorService exec;
    private final Supplier<Inbox> inbox;
    private final Supplier<Rtc> rtc;
    private final boolean relay;
    /** A few requests at once, so a slow answer to one device doesn't hold up another's. */
    private final ExecutorService net = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "call-net");
        t.setDaemon(true);
        return t;
    });
    /** Words for one leg go out one after the other: what's found later never overtakes the description it belongs to. */
    private final Map<String, Deque<Runnable>> lanes = new HashMap<>();
    /** Relay servers' keys for the call being set up, fetched once for everyone in it. */
    private Future<JSONObject> ice;
    private long iceAt;
    /** What was heard already, by the end of its seal: the doorbell and a fetch can both bring it. */
    private final Map<String, Boolean> heard = new LinkedHashMap<String, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> e) {
            return size() > 500;
        }
    };

    /**
     * @param inbox null from it while this phone is in none
     * @param relay whether this is the relay phone (it answers), or a device (it offers)
     */
    public Signals(ScheduledExecutorService exec, Supplier<Inbox> inbox, Supplier<Rtc> rtc, boolean relay) {
        this.exec = exec;
        this.inbox = inbox;
        this.rtc = rtc;
        this.relay = relay;
    }

    // ------------------------------------------------------------------ saying

    /** `ring`: a call is coming in, which the inbox passes on to browsers that are closed (as it does that it stopped). */
    public void say(String call, JSONObject words, boolean ring) {
        Inbox in = inbox.get();
        if (in == null) return;
        if (ring) askIce(in);   // the devices will be at the door in a moment
        boolean over = relay && "stop".equals(words.optString("t"));
        JSONObject body = Wire.obj("call", call, "e", in.seal(words, Wire.aad(call, !relay)), "ring", ring ? true : null, "over", over ? true : null);
        inLane(words.optString("leg", call), () -> post(in, body));
    }

    private static void post(Inbox in, JSONObject body) {
        for (int i = 0; ; i++) {
            try {
                in.post("/v2/call/signal", body);
                return;
            } catch (IOException e) {
                if (i >= 3 || in.refusal(e) != null) {
                    Log.w(TAG, "a word didn't go through: " + e.getMessage());
                    return;
                }
                try {
                    Thread.sleep(300L << i);
                } catch (InterruptedException x) {
                    return;
                }
            }
        }
    }

    private void inLane(String lane, Runnable r) {
        synchronized (lanes) {
            Deque<Runnable> waiting = lanes.get(lane);
            if (waiting != null) {
                waiting.add(r);
                return;
            }
            lanes.put(lane, new ArrayDeque<>());
        }
        net.execute(() -> {
            Runnable now = r;
            while (now != null) {
                try {
                    now.run();
                } catch (RuntimeException e) {
                    Log.w(TAG, "saying something: " + e);
                }
                synchronized (lanes) {
                    now = lanes.get(lane).poll();
                    if (now == null) lanes.remove(lane);
                }
            }
        });
    }

    /** Something else for the inbox, off the calls' thread. */
    public void aside(Runnable r) {
        net.execute(r);
    }

    // ------------------------------------------------------------------ hearing

    /** The doorbell rang for a call: the words came with it, or wait at the inbox. */
    public void rang(JSONObject payload, BiConsumer<String, JSONObject> to) {
        String e = payload.optString("e", "");
        if (e.isEmpty()) catchUp(to);
        else take(payload.optString("call", ""), e, to);
    }

    /** What was said in the last two minutes and didn't get here: this phone was offline, or the words were too long for the doorbell. */
    public void catchUp(BiConsumer<String, JSONObject> to) {
        Inbox in = inbox.get();
        if (in == null) return;
        net.execute(() -> {
            for (int i = 0; i < 3; i++) {
                try {
                    JSONArray items = in.get("/v2/call/signal").optJSONArray("items");
                    if (items != null) exec.execute(() -> takeAll(in, items, to));
                    return;
                } catch (IOException e) {
                    Log.w(TAG, "couldn't fetch: " + e.getMessage());
                    if (in.refusal(e) != null) return;
                    try {
                        Thread.sleep(400L << i);
                    } catch (InterruptedException x) {
                        return;
                    }
                }
            }
        });
    }

    private void take(String call, String e, BiConsumer<String, JSONObject> to) {
        Inbox in = inbox.get();
        if (in == null) return;
        exec.execute(() -> {
            JSONObject words = open(in, call, e);
            if (words != null) to.accept(call, words);
        });
    }

    /** Everything that waited, in order; but a call that rang and stopped meanwhile doesn't ring now. */
    private void takeAll(Inbox in, JSONArray items, BiConsumer<String, JSONObject> to) {
        List<String> calls = new ArrayList<>();
        List<JSONObject> said = new ArrayList<>();
        Set<String> over = new HashSet<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject s = items.optJSONObject(i), words = s == null ? null : open(in, s.optString("call", ""), s.optString("e", ""));
            if (words == null) continue;
            calls.add(s.optString("call"));
            said.add(words);
            if ("stop".equals(words.optString("t"))) over.add(s.optString("call"));
        }
        for (int i = 0; i < said.size(); i++) {
            if (!"ring".equals(said.get(i).optString("t")) || !over.contains(calls.get(i))) to.accept(calls.get(i), said.get(i));
        }
    }

    /** A sealed word as the call's it came with; null when it was heard already, or isn't this inbox's. On the calls' thread. */
    private JSONObject open(Inbox in, String call, String e) {
        if (!Wire.isCall(call) || e.length() < 30 || heard.put(e.substring(e.length() - 22), true) != null) return null;
        try {
            return in.open(e, Wire.aad(call, relay));
        } catch (GeneralSecurityException x) {
            Log.w(TAG, "a word that isn't this inbox's");
            return null;
        }
    }

    // ------------------------------------------------------------------ connecting

    private synchronized Future<JSONObject> askIce(Inbox in) {
        long now = System.currentTimeMillis();
        if (ice == null || now - iceAt > 60_000L || now < iceAt) {
            iceAt = now;
            ice = net.submit(() -> in.get("/v2/call/ice"));
        }
        return ice;
    }

    private synchronized void forgetIce() {
        ice = null;
    }

    /**
     * A connection for a leg, on the calls' thread. Without one there's a code for why: the inbox's own word, or
     * "unreachable".
     */
    public void connection(String leg, Connection.Events events, BiConsumer<Connection, String> then) {
        Inbox in = inbox.get();
        if (in == null) {
            then.accept(null, "unreachable");
            return;
        }
        Future<JSONObject> keys = askIce(in);
        net.execute(() -> {
            JSONObject got = null;
            String refused = null;
            try {
                got = keys.get(8, TimeUnit.SECONDS);
            } catch (Exception e) {
                Log.w(TAG, "no relay servers: " + e.getMessage());   // two phones on one network connect without
                forgetIce();
                if (e.getCause() instanceof IOException) refused = in.refusal((IOException) e.getCause());
            }
            JSONObject servers = got;
            String why = refused;
            exec.execute(() -> {
                if (why != null && !why.isEmpty()) {
                    then.accept(null, why);
                    return;
                }
                Connection made = null;
                try {
                    made = new Leg(rtc.get(), leg, !relay, Rtc.servers(servers), exec, events);
                } catch (RuntimeException | LinkageError e) {
                    Log.e(TAG, "no connection", e);
                }
                then.accept(made, made == null ? "unreachable" : null);
            });
        });
    }
}
