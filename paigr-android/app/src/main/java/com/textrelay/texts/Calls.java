package com.textrelay.texts;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.view.KeyEvent;

import com.textrelay.calls.Awake;
import com.textrelay.calls.CallThread;
import com.textrelay.calls.Connection;
import com.textrelay.calls.Rtc;
import com.textrelay.calls.Signals;

import org.json.JSONObject;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Calls on this phone, put together: Handset decides, the inbox carries its words (Signals), WebRTC the sound; this
 * rings, shows, routes and keeps the phone awake. One per process, made on first use. The screens and the
 * notifications call it from the main thread, where its listeners hear of every change.
 */
final class Calls implements Handset.Air {
    private static final String TAG = "PaigrCalls";

    interface Listener {
        void call(Handset.State s);
    }

    private static Calls instance;

    static synchronized Calls get(Context context) {
        Context app = context.getApplicationContext();
        if (instance == null || instance.app != app) instance = new Calls(app);   // another one only where tests start the app afresh
        return instance;
    }

    /** The one there is, if a call ever made one. */
    static synchronized Calls made() {
        return instance;
    }

    final Context app;
    final Prefs prefs;
    final Handler main = new Handler(Looper.getMainLooper());
    final CallThread exec = new CallThread("paigr-calls");
    final CallAudio audio;
    final Ringer ringer;
    final CallNotes notes;
    final PhoneApp phone;
    private final Signals signals;
    private final Handset handset;
    private Rtc rtc;
    private volatile Handset.State state = new Handset.State();

    // from here on, the main thread's
    private Handset.State shown = state;
    private final List<Listener> listeners = new ArrayList<>();
    private final Awake awake;
    private MediaSession session;
    /** This call is shown by the phone's own Phone app, which rings, routes and ends it. */
    private boolean theirs;

    private Calls(Context app) {
        this.app = app;
        prefs = new Prefs(app);
        audio = new CallAudio(app, this::again);
        ringer = new Ringer(app);
        notes = new CallNotes(app);
        awake = new Awake(app);
        phone = new PhoneApp(this);
        signals = new Signals(exec, this::door, this::rtc, false);
        handset = new Handset(exec, this, SystemClock::elapsedRealtime, this::changed);
    }

    /** Something about the call did: on the calls' thread (tests: on their own). */
    void changed(Handset.State s) {
        Handset.State was = state;
        state = s;
        note(was, s);
        main.post(() -> show(s));
    }

    /** A call's turns, kept for the report a person can copy; how it got through is asked a moment into it. */
    private void note(Handset.State was, Handset.State s) {
        String lines = lines(s);
        if (was.phase == s.phase && was.link.equals(s.link) && was.sound.equals(s.sound) && was.heard == s.heard && lines(was).equals(lines)) return;
        exec.note(s.phase + (s.why.isEmpty() ? "" : " " + s.why) + lines + (s.link.isEmpty() ? "" : ", link " + s.link)
                + (s.sound.isEmpty() ? "" : ", sound " + s.sound + (s.heard ? " heard" : "")));
        if (s.phase == Handset.Phase.TALKING && was.phase != s.phase) {
            exec.schedule(() -> handset.stats(j -> exec.note("through " + j)), 5, TimeUnit.SECONDS);
        }
    }

    /** What each of the relay phone's calls is doing, when there's more than the one. */
    private static String lines(Handset.State s) {
        if (s.all.size() < 2 && (s.all.isEmpty() || s.all.get(0).id.equals(s.call))) return "";
        StringBuilder b = new StringBuilder();
        for (Handset.Line l : s.all) b.append(b.length() == 0 ? " (" : ", ").append(l.state);
        return b.append(")").toString();
    }

    // ------------------------------------------------------------------ what it runs on

    private Signals.Inbox door() {
        Link l = prefs.link();
        if (l == null) return null;
        Hedy h = new Hedy(l);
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
                if (!(e instanceof Hedy.ApiException)) return null;
                Hedy.ApiException a = (Hedy.ApiException) e;
                return !a.word.isEmpty() ? a.word : a.code == 400 || a.code == 404 || a.keyRejected() ? "" : null;
            }
        };
    }

    private Rtc rtc() {
        if (rtc == null) {
            rtc = new Rtc(app, JavaAudioDeviceModule.builder(app)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
                    .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
                    .createAudioDeviceModule(), true);
        }
        return rtc;
    }

    @Override
    public void say(String call, JSONObject words) {
        signals.say(call, words, false);
    }

    @Override
    public void connection(String leg, Connection.Events events, BiConsumer<Connection, String> then) {
        signals.connection(leg, events, then);
    }

    // ------------------------------------------------------------------ what comes from the inbox, on any thread

    /** The doorbell rang for a call. */
    void rang(JSONObject payload) {
        if (!usable()) return;
        Keepalive.wake(app, "ring");   // for the moment it takes to ring, or not to
        signals.rang(payload, this::heard);
    }

    /** The line to the inbox is back: what was said meanwhile. */
    void catchUp() {
        if (usable()) signals.catchUp(this::heard);
    }

    private void heard(String call, JSONObject words) {
        if ("ring".equals(words.optString("t")) && Prefs.RING_OFF.equals(prefs.ringMode())) return;
        handset.heardFromRelay(call, words);
    }

    void networkChanged() {
        exec.execute(handset::networkChanged);
    }

    /** Whether this phone can have calls at all: in an inbox, and not behind Tor, which carries no call's sound. */
    boolean usable() {
        return prefs.link() != null && !prefs.tor();
    }

    // ------------------------------------------------------------------ what the person does

    Handset.State state() {
        return state;
    }

    boolean mayHear() {
        return app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    void answer() {
        exec.execute(handset::answer);
    }

    void decline() {
        exec.execute(handset::decline);
    }

    void hangUp() {
        exec.execute(handset::hangUp);
    }

    /** The phone was put to sleep during a call, which here means the call is over (CallActivity.asleep). */
    void hangUpAsleep() {
        exec.note("put to sleep: hanging up");
        hangUp();
    }

    void end(String why) {
        exec.execute(() -> handset.leave(why));
    }

    void mute(boolean on) {
        exec.execute(() -> handset.mute(on));
    }

    void key(char k) {
        if (!theirs) ringer.key(k);
        exec.execute(() -> handset.keys(String.valueOf(k)));
    }

    void hold(boolean on) {
        exec.execute(() -> handset.hold(on));
    }

    void holdOne(String id, boolean on) {
        exec.execute(() -> handset.hold(id, on));
    }

    void swap() {
        exec.execute(handset::swap);
    }

    void merge() {
        exec.execute(handset::merge);
    }

    void answerSecond() {
        exec.execute(handset::answerSecond);
    }

    void declineSecond() {
        exec.execute(handset::declineSecond);
    }

    void hangUpOne(String id) {
        exec.execute(() -> handset.hangUp(id));
    }

    void fixSound() {
        exec.execute(handset::fixSound);
    }

    /**
     * Calls a number, or the person a conversation is with, once the microphone is allowed (the call screen asks).
     * Emergency numbers never get this far (emergency()).
     */
    void dial(String id, String num, String name, String conv, int sim) {
        exec.execute(() -> {
            if (handset.state().phase == Handset.Phase.TALKING) handset.add(id, num, conv, sim);
            else handset.dial(id, num, name, conv, sim);
        });
    }

    /** Emergency numbers wherever this phone is, and the best known ones besides: for its own dialer, never for Paigr. */
    boolean emergency(String num) {
        String n = num == null ? "" : num.replaceAll("[,;].*$", "").replaceAll("[^0-9]", "");
        if (n.equals("911") || n.equals("112") || n.equals("999") || n.equals("000") || n.equals("933")) return true;
        try {
            TelephonyManager t = app.getSystemService(TelephonyManager.class);
            return !n.isEmpty() && t != null && t.isEmergencyNumber(n);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** A number tapped in another app can be called from here, once there's a relay phone that carries calls. */
    void takeNumbers(boolean on) {
        android.content.ComponentName c = new android.content.ComponentName(app.getPackageName(), "com.textrelay.texts.PhoneNumbers");
        PackageManager pm = app.getPackageManager();
        try {
            boolean is = pm.getComponentEnabledSetting(c) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
            if (is != on) pm.setComponentEnabledSetting(c, on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
        } catch (RuntimeException e) {
            exec.note("numbers: " + e);
        }
    }

    /** A volume key, or the power key, while it rings: quiet here, and the call goes on ringing for the caller. */
    void silence() {
        ringer.stop();
    }

    // ------------------------------------------------------------------ on the main thread: ringing, showing, sound

    void listen(Listener l) {
        listeners.add(l);
        l.call(shown);
    }

    void unlisten(Listener l) {
        listeners.remove(l);
    }

    private void again() {
        for (Listener l : new ArrayList<>(listeners)) l.call(shown);
    }

    private void show(Handset.State s) {
        Handset.State was = shown;
        shown = s;
        boolean other = !s.call.equals(was.call);
        boolean rings = s.phase == Handset.Phase.RINGING, rang = was.phase == Handset.Phase.RINGING && !other;
        if (was.phase == Handset.Phase.RINGING && !(rings && rang)) quiet();
        if (rings && !rang) ring(s);
        if (s.busy()) awake.on(true);
        if (s.inCall() && (!was.inCall() || other)) begin(s);
        if (!theirs) ringer.ringback(s.phase == Handset.Phase.CALLING && !s.heard);
        if (s.waiting != null && was.waiting == null && !theirs) ringer.waiting();
        if (s.inCall() && !theirs) notes.update(s);
        phone.changed(s);
        if (!s.inCall() && was.inCall()) finish(s);
        if (!s.busy()) awake.on(false);
        again();
        if (s.phase == Handset.Phase.IDLE) theirs = false;
    }

    private void ring(Handset.State s) {
        theirs = phone.rings(s, () -> {
            // The phone's own app wouldn't take it: shown here after all.
            if (shown.phase != Handset.Phase.RINGING || !shown.call.equals(s.call)) return;
            theirs = false;
            ringHere(shown);
        });
        if (!theirs) ringHere(s);
    }

    private void ringHere(Handset.State s) {
        boolean silent = Prefs.RING_SILENT.equals(prefs.ringMode());
        notes.incoming(s);
        if (!silent) ringer.ring(onThePhoneAlready());
        // The notification's full screen opens it over the lock screen; with this app in front (or allowed over others), at once.
        if (App.visible() || Settings.canDrawOverlays(app) || !notes.allowed()) CallActivity.open(app, null);
    }

    private void quiet() {
        ringer.stop();
        notes.incomingGone();
    }

    /** A call on this phone's own SIM. */
    private boolean onThePhoneAlready() {
        AudioManager a = app.getSystemService(AudioManager.class);
        return a != null && a.getMode() == AudioManager.MODE_IN_CALL;
    }

    /** A call from here that the phone's own Phone app shows. */
    void shownByPhoneApp() {
        theirs = true;
    }

    boolean shownElsewhere() {
        return theirs;
    }

    /** Android's Phone app won't have this call after all: it rings here. */
    void refusedByPhoneApp(String id) {
        if (!theirs || shown.phase != Handset.Phase.RINGING || !shown.call.equals(id)) return;
        theirs = false;
        ringHere(shown);
    }

    private void begin(Handset.State s) {
        if (!theirs) audio.begin();
        CallService.start(app);
        if (session == null && !theirs) {
            // A headset's button: answers, hangs up.
            try {
                session = new MediaSession(app, "paigr-call");
                session.setCallback(new MediaSession.Callback() {
                    @Override
                    public boolean onMediaButtonEvent(Intent i) {
                        KeyEvent e = i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                        if (e != null && e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) hangUp();
                        return true;
                    }
                }, main);
                session.setPlaybackState(new PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY_PAUSE)
                        .setState(PlaybackState.STATE_PLAYING, 0, 1f).build());
                session.setActive(true);
            } catch (RuntimeException e) {
                session = null;
            }
        }
    }

    private void finish(Handset.State s) {
        long tone = 0;
        if (!theirs) {
            ringer.over(s.why);
            tone = "busy".equals(s.why) || "line".equals(s.why) ? 1_700 : 350;
        }
        if (session != null) session.release();
        session = null;
        main.postDelayed(() -> {
            if (!shown.inCall()) audio.end();
        }, tone);
        CallService.stop();
        notes.ongoingGone();
    }

    /** How calls are set up on this phone, for whoever has to find out why they don't work. No numbers, no names. */
    String report() {
        Handset.State s = state;
        return "call: " + s.phase + " " + s.link + " " + s.sound + (s.why.isEmpty() ? "" : " " + s.why)
                + "\nmicrophone: " + (mayHear() ? "allowed" : "not allowed") + "\nnotifications: " + (notes.allowed() ? "allowed" : "not allowed")
                + ", full screen: " + notes.fullScreen() + "\nphone app: " + phone.about() + "\nroutes: " + audio.routes()
                + (exec.trouble().isEmpty() ? "" : "\ntrouble: " + exec.trouble())
                + "\nphone: " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + "\n" + exec.story();
    }
}
