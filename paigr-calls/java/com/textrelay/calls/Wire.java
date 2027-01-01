package com.textrelay.calls;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.regex.Pattern;

/**
 * What the two phones of a call say to each other, and how each piece is bound to its call (PROTOCOL.md, "Calls").
 * While a call is being set up the words go through the inbox, sealed with the inbox key; once the two are connected
 * they go over the connection itself.
 */
public final class Wire {
    private Wire() {}

    /** Up to this many characters, a sealed signal rides in the doorbell itself; a longer one is fetched. */
    public static final int INLINE_MAX = 3000;
    /** A ring or a request older than this is from a call that is over. */
    public static final long FRESH_MS = 10 * 60_000L;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern CALL = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern LEG = Pattern.compile("[0-9a-f]{16}");

    /** A call's id, made fresh by whichever phone starts it: what was sealed for one call never opens as another's. */
    public static String newCall() {
        return hex(16);
    }

    /** One device's connection within a call. */
    public static String newLeg() {
        return hex(8);
    }

    private static String hex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        StringBuilder s = new StringBuilder(bytes * 2);
        for (byte x : b) s.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return s.toString();
    }

    public static boolean isCall(String s) {
        return s != null && CALL.matcher(s).matches();
    }

    public static boolean isLeg(String s) {
        return s != null && LEG.matcher(s).matches();
    }

    /** What a signal is sealed for: its call, and whether it's for the relay phone ("o") or the inbox's devices ("i"). */
    public static String aad(String call, boolean toRelay) {
        return "tr2:call:" + call + ":" + (toRelay ? "o" : "i");
    }

    /** What a finished call's record is sealed for. */
    public static String aadLog(String call) {
        return "tr2:calls:" + call;
    }

    /** A JSON object from literal names and plain values. */
    public static JSONObject obj(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) if (pairs[i + 1] != null) o.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return o;
    }

    public static JSONArray array(Iterable<?> items) {
        JSONArray a = new JSONArray();
        for (Object x : items) a.put(x);
        return a;
    }
}
