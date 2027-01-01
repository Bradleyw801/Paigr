package com.textrelay.relay;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.DisconnectCause;
import android.telecom.InCallService;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;

/**
 * The calls on this phone's SIM, as Android tells of them. Android binds this beside the phone's own Phone app, which
 * keeps its call screen: this has none. Everything happens on the main thread; CallDesk passes it on.
 */
public final class HomeCalls extends InCallService {
    private static volatile HomeCalls bound;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Keys waiting to be pressed in the call: a network hears them only one at a time, each for a moment. */
    private final Queue<Character> keys = new ArrayDeque<>();
    private Call toneIn;

    /** The running service, while Android has any call; null otherwise. */
    static HomeCalls now() {
        return bound;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        bound = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (bound == this) bound = null;
        CallDesk.get(this).noCalls();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (bound == this) bound = null;
        super.onDestroy();
    }

    private final Call.Callback watch = new Call.Callback() {
        @Override
        public void onStateChanged(Call call, int state) {
            tell(call);
        }

        @Override
        public void onDetailsChanged(Call call, Call.Details details) {
            tell(call);
        }

        @Override
        public void onParentChanged(Call call, Call parent) {
            tell(call);
        }
    };

    @Override
    public void onCallAdded(Call call) {
        call.registerCallback(watch, main);
        tell(call);
    }

    @Override
    public void onCallRemoved(Call call) {
        call.unregisterCallback(watch);
        CallDesk.get(this).gone(call, whyOver(call));
    }

    private void tell(Call call) {
        Call.Details d = call.getDetails();
        if (d == null) return;
        int s = Build.VERSION.SDK_INT >= 31 ? d.getState() : call.getState();
        if (s == Call.STATE_SELECT_PHONE_ACCOUNT) pickSim(call, d);
        if (s == Call.STATE_DISCONNECTED) {
            CallDesk.get(this).gone(call, whyOver(call));
            return;
        }
        // Part of a conference, which is a call of its own beside it.
        String state = call.getParent() != null ? "joined" : stateOf(s);
        if (state == null) return;
        boolean conference = d.hasProperty(Call.Details.PROPERTY_CONFERENCE);
        Uri handle = d.getHandle();
        String number = handle == null || conference ? "" : Uri.decode(handle.getEncodedSchemeSpecificPart());
        if (handle != null && "sip".equals(handle.getScheme()) && number.contains("@")) number = number.substring(0, number.indexOf('@'));
        if (handle != null && "voicemail".equals(handle.getScheme()) && number.isEmpty()) number = "voicemail";
        String name = conference ? "Conference call" : d.getCallerDisplayName();
        CallDesk.get(this).call(call, state, d.getCallDirection() == Call.Details.DIRECTION_OUTGOING, number, name == null ? "" : name, d.getAccountHandle());
    }

    /** "ringing", "dialing", "active" or "held"; null for a moment in between, which changes nothing. */
    static String stateOf(int s) {
        switch (s) {
            case Call.STATE_RINGING:
            case 13:   // STATE_SIMULATED_RINGING: after the phone's own assistant screened it
                return "ringing";
            case Call.STATE_CONNECTING:
            case Call.STATE_DIALING:
            case Call.STATE_PULLING_CALL:
            case Call.STATE_SELECT_PHONE_ACCOUNT:
                return "dialing";
            case Call.STATE_ACTIVE: return "active";
            case Call.STATE_HOLDING: return "held";
            default: return null;
        }
    }

    private static String whyOver(Call call) {
        DisconnectCause c = call.getDetails() == null ? null : call.getDetails().getDisconnectCause();
        if (c == null) return "remote";
        switch (c.getCode()) {
            case DisconnectCause.LOCAL:
            case DisconnectCause.CANCELED: return "local";
            case DisconnectCause.MISSED: return "missed";
            case DisconnectCause.REJECTED: return "declined";
            case DisconnectCause.BUSY: return "busy";
            case DisconnectCause.ERROR:
            case DisconnectCause.RESTRICTED:
            case DisconnectCause.CONNECTION_MANAGER_NOT_SUPPORTED: return "failed";
            default: return "remote";
        }
    }

    /** A phone with two SIMs that asks each time: the first it offers, since nobody is there to tap. */
    private void pickSim(Call call, Call.Details d) {
        List<PhoneAccountHandle> offered = d.getIntentExtras() == null ? null
                : d.getIntentExtras().getParcelableArrayList(Call.AVAILABLE_PHONE_ACCOUNTS);
        if (offered == null || offered.isEmpty()) offered = CallDesk.get(this).sims();
        if (!offered.isEmpty() && CallDesk.get(this).ours()) call.phoneAccountSelected(offered.get(0), false);
    }

    // ------------------------------------------------------------------ what the desk does with a call

    void answer(Call call) {
        main.post(() -> call.answer(VideoProfile.STATE_AUDIO_ONLY));
    }

    void decline(Call call) {
        main.post(() -> call.reject(false, null));
    }

    void hangUp(Call call) {
        main.post(call::disconnect);
    }

    void hold(Call call, boolean on) {
        main.post(() -> {
            if (on) call.hold();
            else call.unhold();
        });
    }

    void merge(Call call) {
        main.post(() -> {
            List<Call> with = call.getConferenceableCalls();
            if (!with.isEmpty()) call.conference(with.get(0));
            else if (call.getDetails().can(Call.Details.CAPABILITY_MERGE_CONFERENCE)) call.mergeConference();
        });
    }

    void tone(Call call, char key) {
        main.post(() -> {
            keys.add(key);
            if (toneIn != null) return;
            toneIn = call;
            press();
        });
    }

    private void press() {
        Character k = keys.poll();
        Call call = toneIn;
        if (k == null || call == null) {
            toneIn = null;
            return;
        }
        call.playDtmfTone(k);
        main.postDelayed(() -> {
            call.stopDtmfTone();
            main.postDelayed(this::press, 90);
        }, 180);
    }

    /** The room this phone is in stays out of the call, and the call out of the room. */
    void keepQuiet() {
        main.post(() -> {
            setMuted(true);
            setAudioRoute(CallAudioState.ROUTE_WIRED_OR_EARPIECE);
        });
    }

    static boolean canPlace(android.content.Context c) {
        return c.getSystemService(TelecomManager.class) != null;
    }
}
