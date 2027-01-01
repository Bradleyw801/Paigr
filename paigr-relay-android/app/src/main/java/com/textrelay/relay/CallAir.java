package com.textrelay.relay;

import android.util.Log;

import com.textrelay.calls.Connection;
import com.textrelay.calls.Rtc;
import com.textrelay.calls.Signals;
import com.textrelay.calls.Wire;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The way between the Switchboard and the inbox's devices: words about a call, sealed for that call and sent through
 * the inbox; the connections made with them (Signals has both); and the list of calls that are over.
 */
final class CallAir implements Switchboard.Air {
    private static final String TAG = "PaigrCalls";

    /** Who a number is, here: the phone's contacts and conversations. */
    interface Book {
        /** The number behind one of this phone's conversations, by the id the inbox knows it under, or null. */
        String numberOf(String conversation);

        /** { name, conv }, either left out when unknown. */
        JSONObject who(String number);
    }

    /** Finished calls the inbox hasn't got yet (Prefs). */
    interface Records {
        JSONArray callRecords();

        void addCallRecord(JSONObject record);

        void dropCallRecord(String call);

        void dropCallRecords();
    }

    private final Supplier<Hedy2> inbox;
    private final Supplier<Link> link;
    private final Signals signals;
    private final Book book;
    private final Records records;

    CallAir(ScheduledExecutorService exec, Supplier<Link> link, Supplier<Hedy2> inbox, Supplier<Rtc> rtc, Book book, Records records) {
        this.link = link;
        this.inbox = inbox;
        this.book = book;
        this.records = records;
        signals = new Signals(exec, this::door, rtc, true);
    }

    /** The inbox this phone is in now, or null. */
    private Signals.Inbox door() {
        Hedy2 h = inbox.get();
        Link l = link.get();
        if (h == null || l == null) return null;
        return new Signals.Inbox() {
            @Override
            public JSONObject get(String path) throws IOException {
                return h.get(path);
            }

            @Override
            public JSONObject post(String path, JSONObject body) throws IOException {
                return h.post(path, body);
            }

            @Override
            public String seal(JSONObject words, String aad) {
                return l.seal(words, aad);
            }

            @Override
            public JSONObject open(String sealed, String aad) throws GeneralSecurityException {
                return l.open(sealed, aad);
            }

            @Override
            public String refusal(IOException e) {
                return e instanceof Hedy.ApiException && ((Hedy.ApiException) e).refused() ? "" : null;
            }
        };
    }

    // ------------------------------------------------------------------ to the devices, and from them

    @Override
    public void say(String call, JSONObject signal, boolean ring) {
        signals.say(call, signal, ring);
    }

    @Override
    public void connection(String leg, Connection.Events events, Consumer<Connection> then) {
        signals.connection(leg, events, (made, why) -> then.accept(made));
    }

    @Override
    public String numberOf(String conversation) {
        return book.numberOf(conversation);
    }

    @Override
    public JSONObject who(String number) {
        return book.who(number);
    }

    void rang(JSONObject payload, BiConsumer<String, JSONObject> board) {
        signals.rang(payload, board);
    }

    void catchUp(BiConsumer<String, JSONObject> board) {
        signals.catchUp(board);
    }

    // ------------------------------------------------------------------ the list of calls

    @Override
    public void finished(String call, JSONObject entry) {
        if (entry.optString("num").isEmpty() && "Conference call".equals(entry.optString("name"))) return;   // its people have lines of their own
        Link l = link.get();
        if (l == null) return;
        put(entry, "id", call);
        records.addCallRecord(Json.obj("call", call, "at", entry.optLong("ts"), "secs", entry.optLong("secs"),
                "missed", "missed".equals(entry.optString("how")), "e", l.seal(entry, Wire.aadLog(call))));
        signals.aside(this::sendRecords);
    }

    /** Sends the calls the inbox hasn't got yet; what doesn't go through now goes with a later check. */
    void sendRecords() {
        Hedy2 h = inbox.get();
        JSONArray waiting = records.callRecords();
        if (h == null || waiting.length() == 0) return;
        try {
            JSONArray some = new JSONArray();
            for (int i = 0; i < waiting.length() && i < 20; i++) some.put(waiting.opt(i));
            JSONArray results = h.post("/v2/relay/calls", Json.obj("items", some)).optJSONArray("results");
            for (int i = 0; results != null && i < results.length(); i++) records.dropCallRecord(results.optJSONObject(i).optString("call"));
        } catch (Hedy.ApiException e) {
            if (e.code == 404 || e.refused()) records.dropCallRecords();   // an inbox server from before calls
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "the list of calls waits: " + e.getMessage());
        }
    }

    private static void put(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (JSONException ignored) {
            // literal keys, plain values
        }
    }
}
