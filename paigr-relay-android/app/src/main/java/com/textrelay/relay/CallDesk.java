package com.textrelay.relay;

import android.Manifest;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telecom.Call;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;

import com.textrelay.calls.Awake;
import com.textrelay.calls.CallThread;
import com.textrelay.calls.Rtc;
import com.textrelay.calls.Wire;

import org.json.JSONObject;
import org.webrtc.audio.LineAudio;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Calls on this phone, put together: the Switchboard decides, Android's calls come from HomeCalls, their sound from the
 * helper (CallSound, CallHelper), and the devices are reached through the inbox. One per process. Off until turned on
 * on the Calls screen.
 */
final class CallDesk implements Switchboard.Line, CallAir.Book {
    private static final String TAG = "PaigrCalls";

    // Whether calls can go through this phone, as the heartbeat says it: a code each device puts in its own words.
    static final String READY = "ready", OFF = "off", NO_ANDROID = "android", NO_PHONE = "no_phone", TOR = "tor", PERMISSION = "permission",
            ACCESS = "access", PLAN = "plan", UNLINKED = "unlinked";

    private static CallDesk instance;

    static synchronized CallDesk get(Context context) {
        Context app = context.getApplicationContext();
        if (instance == null || instance.context != app) instance = new CallDesk(app);   // another one only where tests start the app afresh
        return instance;
    }

    private final Context context;
    private final Prefs prefs;
    final CallThread exec = new CallThread("paigr-calls");
    final CallHelper helper;
    final CallSound sound;
    final Switchboard board;
    private final CallAir air;
    private Rtc rtc;
    private final Map<Call, String> ids = new IdentityHashMap<>();
    private final Map<String, Call> calls = new HashMap<>();
    /** The last state noted for each (CallThread.note). */
    private final Map<String, String> told = new HashMap<>();
    /** The number of the call a device asked for last. */
    private String wanted = "";
    private volatile boolean allowed = true;
    private final Awake awake;
    /** When a device was last in a call as this app stopped, if it was: that call may still be on (endLeftOver). */
    private volatile long leftAt;
    private ScheduledFuture<?> marking;
    /** The Calls screen's test: the next call is answered here and played back to whoever calls. */
    private volatile boolean echoNext;
    private volatile Runnable watcher;

    private CallDesk(Context context) {
        this.context = context;
        this.prefs = Relay.get(context).prefs;
        leftAt = prefs.carriedAt();
        awake = new Awake(context);
        helper = new CallHelper(context, this::changed);
        sound = new CallSound(exec, helper, new CallSound.Memory() {
            @Override
            public int way() {
                return prefs.soundWay();
            }

            @Override
            public void remember(int way) {
                prefs.setSoundWay(way);
            }
        }, this::soundChanged);
        air = new CallAir(exec, prefs::link, () -> Relay.get(context).hedy2(), this::rtc, this, prefs);
        board = new Switchboard(exec, this, sound, air);
    }

    // ------------------------------------------------------------------ on and off

    /** Follows the switch on the Calls screen, and whether this phone is in an inbox. */
    void refresh() {
        boolean on = prefs.calls() && prefs.link() != null;
        exec.execute(() -> board.setOn(on && allowed && !prefs.tor()));
        if (on && Build.VERSION.SDK_INT >= 31) helper.start();
        else if (!on) helper.stop();
    }

    void setOn(boolean on) {
        prefs.setCalls(on);
        refresh();
        changed();
    }

    /** What keeps calls from going through this phone, or "ready". */
    String state() {
        if (!prefs.calls()) return OFF;
        if (prefs.link() == null) return UNLINKED;
        if (Build.VERSION.SDK_INT < 31) return NO_ANDROID;
        if (!hasPhone()) return NO_PHONE;
        if (prefs.tor()) return TOR;
        if (!allowed) return PLAN;
        String h = helper.state();
        if (!CallHelper.READY.equals(h)) return h;
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED
                || context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return PERMISSION;
        if (!followsCalls()) return ACCESS;
        return READY;
    }

    boolean hasPhone() {
        PackageManager pm = context.getPackageManager();
        return pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) && HomeCalls.canPlace(context);
    }

    /** Whether Android lets this app follow calls beside the Phone app (the helper turns it on). */
    private boolean followsCalls() {
        AppOpsManager ops = context.getSystemService(AppOpsManager.class);
        try {
            return ops != null && ops.unsafeCheckOpNoThrow("android:manage_ongoing_calls", android.os.Process.myUid(), context.getPackageName())
                    == AppOpsManager.MODE_ALLOWED;
        } catch (RuntimeException e) {
            return true;   // this Android doesn't say; a call will tell
        }
    }

    /** The heartbeat's word on calls. */
    JSONObject about() {
        return Json.obj("state", state(), "sims", sims().size(), "voicemail", hasVoicemail());
    }

    /** What the server says back: whether this inbox may use calls. */
    void heartbeatSaid(JSONObject r) {
        if (!r.has("callsAllowed")) return;
        boolean now = r.optBoolean("callsAllowed", true);
        if (now == allowed) return;
        allowed = now;
        refresh();
        changed();
    }

    void watch(Runnable r) {
        watcher = r;
    }

    private void changed() {
        Runnable w = watcher;
        if (w != null) w.run();
        String s = state();
        if (!s.equals(saidState)) {
            saidState = s;
            exec.note("calls " + s);
            Relay.get(context).checkIn();   // the devices hear of it now
        }
        if (leftAt != 0 && CallHelper.READY.equals(helper.state())) endLeftOver();
    }

    /** How often a call's being on is written down, and how old that may be for the call to be the same one still. */
    private static final long MARK_SECONDS = 30, LEFT_MS = 150_000;

    /** Another device is in a call, or none is: kept where the next start of this app finds it. */
    private void mark() {
        if (board.ownerLeg() != null && !ids.isEmpty()) {
            prefs.setCarriedAt(System.currentTimeMillis());
            if (marking == null) marking = exec.scheduleWithFixedDelay(this::mark, MARK_SECONDS, MARK_SECONDS, TimeUnit.SECONDS);
        } else {
            if (marking != null) marking.cancel(false);
            marking = null;
            prefs.setCarriedAt(0);
        }
    }

    /**
     * This app stopped with a device in a call: an update, or a crash. The call went on without the two of them, and
     * whoever is at the other end talks to nobody. It ends now that there's a helper to end it.
     */
    private void endLeftOver() {
        long age = System.currentTimeMillis() - leftAt;
        leftAt = 0;
        exec.execute(() -> {
            if (board.ownerLeg() != null) return;   // a device is in one already, and that one is looked after
            prefs.setCarriedAt(0);
            if (age < 0 || age > LEFT_MS || !inCall()) return;
            exec.note("hung up a call left from before this app started");
            helper.hangUp();
        });
    }

    private boolean inCall() {
        TelecomManager t = context.getSystemService(TelecomManager.class);
        try {
            return t != null && t.isInCall();
        } catch (SecurityException e) {
            return false;
        }
    }

    private volatile String saidState = "";
    private String saidSound = "";

    /** The sound changed: the device in the call sees it. */
    private void soundChanged() {
        String now = sound.state() + (sound.heard() ? " heard" : "");
        if (!now.equals(saidSound)) exec.note("sound " + (now.isEmpty() ? "closed" : now) + " " + helper.about());
        saidSound = now;
        board.tell();
        Runnable w = watcher;
        if (w != null) w.run();
    }

    // ------------------------------------------------------------------ Android's calls, from the main thread

    void call(Call call, String state, boolean out, String number, String name, PhoneAccountHandle sim) {
        exec.execute(() -> {
            String id = ids.get(call);
            if (id == null) {
                String asked = board.placing();
                id = out && asked != null && sameNumber(wanted, number) ? asked : Wire.newCall();
                ids.put(call, id);
                calls.put(id, call);
                awake.on(true);
            }
            if (echoNext && "ringing".equals(state)) {
                echoNext = false;
                echo = id;
                answer(id);
            }
            if (id.equals(echo)) {
                if ("active".equals(state)) startEcho();
                return;
            }
            if (!state.equals(told.put(id, state))) exec.note((out ? "outgoing " : "incoming ") + state + (board.ownerLeg() != null ? ", with a device" : ""));
            board.line(id, state, out, number, name, simOf(sim));
            mark();
            if ("active".equals(state) && board.ownerLeg() != null) {
                HomeCalls h = HomeCalls.now();
                if (h != null) h.keepQuiet();
            }
        });
    }

    void gone(Call call, String why) {
        exec.execute(() -> {
            String id = ids.remove(call);
            if (id == null) return;
            calls.remove(id);
            told.remove(id);
            exec.note("over, " + why + (sound.problem.isEmpty() ? "" : ", sound " + sound.problem));
            if (id.equals(echo)) stopEcho();
            else board.over(id, why);
            mark();
            if (ids.isEmpty()) awake.on(false);
        });
    }

    /** Android has no more calls: whatever is still here ended without a word. */
    void noCalls() {
        exec.execute(() -> {
            for (Call c : new ArrayList<>(ids.keySet())) gone(c, "remote");
        });
    }

    /** Whether a call Android asks about is one a device asked for (from the main thread). */
    boolean ours() {
        return board.placing() != null;
    }

    /** The same number, written two ways: what was asked for, and what Android made of it. */
    static boolean sameNumber(String asked, String shown) {
        if (shown.isEmpty() || "voicemail".equals(asked)) return true;
        String a = asked.replaceAll("[,;].*$", "").replaceAll("[^0-9*#]", ""), b = shown.replaceAll("[,;].*$", "").replaceAll("[^0-9*#]", "");
        if (a.equals(b)) return true;
        int n = Math.min(7, Math.min(a.length(), b.length()));
        return n >= 3 && a.substring(a.length() - n).equals(b.substring(b.length() - n));
    }

    // ------------------------------------------------------------------ Switchboard.Line

    private interface Act {
        void on(HomeCalls h, Call c);
    }

    private void with(String id, Act act) {
        HomeCalls h = HomeCalls.now();
        Call c = calls.get(id);
        if (h != null && c != null) act.on(h, c);
    }

    @Override
    public void answer(String call) {
        with(call, HomeCalls::answer);
    }

    @Override
    public void decline(String call) {
        with(call, HomeCalls::decline);
    }

    @Override
    public void hangUp(String call) {
        with(call, HomeCalls::hangUp);
    }

    @Override
    public void hold(String call, boolean on) {
        with(call, (h, c) -> h.hold(c, on));
    }

    @Override
    public void tone(String call, char key) {
        with(call, (h, c) -> h.tone(c, key));
    }

    @Override
    public void merge(String call) {
        with(call, HomeCalls::merge);
    }

    @Override
    public String place(String call, String number, int sim) {
        TelecomManager t = context.getSystemService(TelecomManager.class);
        if (t == null) return "failed";
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return "permission";
        wanted = number;
        Bundle extras = new Bundle();
        List<PhoneAccountHandle> sims = sims();
        if (sim > 0 && sim <= sims.size()) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, sims.get(sim - 1));
        try {
            t.placeCall("voicemail".equals(number) ? Uri.fromParts(PhoneAccount.SCHEME_VOICEMAIL, "", null)
                    : Uri.fromParts(PhoneAccount.SCHEME_TEL, number, null), extras);
            return null;
        } catch (RuntimeException e) {
            Log.w(TAG, "the call wasn't placed: " + e);
            return "failed";
        }
    }

    /** Emergency numbers wherever this phone is, and the best known ones besides. */
    @Override
    public boolean emergency(String number) {
        String n = number.replaceAll("[,;].*$", "").replaceAll("[^0-9]", "");
        if (n.equals("911") || n.equals("112") || n.equals("999") || n.equals("000") || n.equals("933")) return true;
        try {
            TelephonyManager t = context.getSystemService(TelephonyManager.class);
            return t != null && t.isEmergencyNumber(number);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** This phone's SIMs, as calls go out on them, in the order of their slots. */
    List<PhoneAccountHandle> sims() {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return new ArrayList<>();
        TreeMap<Integer, PhoneAccountHandle> out = new TreeMap<>();
        try {
            TelecomManager t = context.getSystemService(TelecomManager.class);
            TelephonyManager phone = context.getSystemService(TelephonyManager.class);
            if (t == null || phone == null || Build.VERSION.SDK_INT < 30) return new ArrayList<>();
            for (PhoneAccountHandle h : t.getCallCapablePhoneAccounts()) {
                int plan = phone.getSubscriptionId(h);
                if (plan == SubscriptionManager.INVALID_SUBSCRIPTION_ID) continue;   // an internet phone service, not a SIM
                int slot = SubscriptionManager.getSlotIndex(plan);
                out.put(slot < 0 ? 1000 + out.size() : slot, h);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "no SIMs to be seen: " + e);
        }
        return new ArrayList<>(out.values());
    }

    /** Which SIM a call is on, when there's more than one to tell apart. */
    private int simOf(PhoneAccountHandle sim) {
        List<PhoneAccountHandle> all = sims();
        return all.size() < 2 || sim == null ? 0 : all.indexOf(sim) + 1;
    }

    private boolean hasVoicemail() {
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return false;
        try {
            TelephonyManager t = context.getSystemService(TelephonyManager.class);
            return t != null && t.getVoiceMailNumber() != null && !t.getVoiceMailNumber().isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ the inbox

    private Rtc rtc() {
        if (rtc == null) rtc = new Rtc(context, new LineAudio(context, sound), false);
        return rtc;
    }

    @Override
    public String numberOf(String conversation) {
        Link l = prefs.link();
        if (l == null) return null;
        String local = l.localConv(conversation, null);
        if (local == null) local = l.localConv(conversation, prefs.allConversations());
        if (local == null) return null;
        local = prefs.foldedInto(local);
        if (Conversations.startedHere(local)) return local.substring(3);
        if (Boolean.TRUE.equals(prefs.group(local))) return null;
        String n = prefs.number(local);
        if (n != null) return n;
        return prefs.participants(local).size() == 1 ? prefs.participants(local).iterator().next() : null;
    }

    @Override
    public JSONObject who(String number) {
        Conversations c = Relay.get(context).conversations;
        Link l = prefs.link();
        String name = "voicemail".equals(number) ? "Voicemail" : c.contactName(number);
        String conv = c.withPerson(number);
        return Wire.obj("name", name, "conv", conv != null && l != null ? l.convId(conv) : null);
    }

    /** The doorbell rang for a call. */
    void rang(JSONObject payload) {
        if (prefs.calls()) air.rang(payload, board::heard);
    }

    /** The line to the inbox is back: what was said meanwhile. */
    void catchUp() {
        if (prefs.calls()) air.catchUp(board::heard);
    }

    /** With each check-in: finished calls the inbox hasn't got yet. */
    void sendRecords() {
        air.sendRecords();
    }

    // ------------------------------------------------------------------ the Calls screen's test

    private String echo;
    private Thread echoing;

    /** The next call is answered here and its sound sent straight back: whoever calls hears themselves when both ways work. */
    void echoNextCall(boolean on) {
        echoNext = on;
        changed();
    }

    boolean echoWaiting() {
        return echoNext;
    }

    boolean echoRunning() {
        return echoing != null;
    }

    private void startEcho() {
        if (echoing != null) return;
        HomeCalls h = HomeCalls.now();
        if (h != null) h.keepQuiet();
        sound.open();
        sound.live(true);
        Thread t = new Thread(() -> {
            java.nio.ByteBuffer frame = java.nio.ByteBuffer.allocateDirect(LineAudio.FRAME_BYTES).order(java.nio.ByteOrder.nativeOrder());
            java.util.ArrayDeque<byte[]> late = new java.util.ArrayDeque<>();
            while (!Thread.currentThread().isInterrupted()) {
                sound.listen(frame);
                byte[] b = new byte[LineAudio.FRAME_BYTES];
                frame.clear();
                frame.get(b);
                late.add(b);
                // Nearly a second late, so it's plainly an echo and not the phone's own sidetone.
                byte[] old = late.size() > 80 ? late.poll() : new byte[LineAudio.FRAME_BYTES];
                frame.clear();
                frame.put(old);
                sound.speak(frame);
            }
        }, "call-echo");
        echoing = t;
        t.start();
        changed();
    }

    private void stopEcho() {
        echo = null;
        Thread t = echoing;
        echoing = null;
        if (t != null) t.interrupt();
        sound.live(false);
        sound.close();
        changed();
    }

    /** The test call, hung up from the screen. */
    void endEcho() {
        exec.execute(() -> {
            if (echo != null) hangUp(echo);
        });
    }

    /** Everything about how calls are set up here, for whoever has to find out why they don't work. No numbers, no names. */
    String report() {
        return "calls: " + state() + "\nsound: " + sound.state() + " way " + prefs.soundWay() + (sound.problem.isEmpty() ? "" : " (" + sound.problem + ")")
                + "\nhelper: " + helper.state() + " " + helper.about() + " " + helper.story() + (exec.trouble().isEmpty() ? "" : "\ntrouble: " + exec.trouble()) + "\nsims: " + sims().size() + "\nphone: " + Build.MANUFACTURER + " "
                + Build.MODEL + ", Android " + Build.VERSION.RELEASE + "\n" + helper.prepared() + exec.story();
    }

}
