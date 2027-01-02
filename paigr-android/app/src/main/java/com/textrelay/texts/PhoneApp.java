package com.textrelay.texts;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.util.Log;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;

import com.textrelay.calls.Wire;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Calls in the phone's own Phone app: Paigr as one of Android's calling accounts (PhoneLine). A call rings there like
 * any other, with that app's screen, the phone's own answer and hang-up keys, its headsets and its car, and that app
 * can call out over the relay phone. Off until the person turns it on, here and in Android's list of calling accounts;
 * without it, and on a system that has none of this, Paigr's own call screen does everything. On the main thread.
 */
final class PhoneApp {
    private static final String TAG = "PaigrCalls";
    static final String EXTRA_ID = "com.textrelay.texts.call";
    /** How long Android has to put a call through to PhoneLine before it's shown here instead. */
    private static final long PATIENCE_MS = 3_500;

    private final Calls calls;
    /** Calls Android was told of, by the relay phone's id for them; and those it took. */
    private final Set<String> offered = new HashSet<>();

    PhoneApp(Calls calls) {
        this.calls = calls;
        // Android keeps the account, and whether it's turned on, but not through everything (a restored backup, a cleared
        // Phone app): said again each time this starts, it's there.
        if (calls.prefs.phoneApp()) calls.main.post(() -> {
            if (calls.prefs.phoneApp()) register();
        });
    }

    static PhoneAccountHandle handle(Context c) {
        return new PhoneAccountHandle(new ComponentName(c, PhoneLine.class), "paigr");
    }

    private TelecomManager telecom() {
        return calls.app.getSystemService(TelecomManager.class);
    }

    /** Whether this system has such a thing at all. */
    boolean possible() {
        return telecom() != null && calls.app.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY);
    }

    /** For tests: whether the phone they run on has a hang-up key. */
    static Boolean hangUpKeyForTests;

    /**
     * Whether this phone has a hang-up key of its own. Android keeps that key from every app: it ends the Phone app's
     * calls, and during anyone else's it puts the phone to sleep, or does nothing. On some keypad phones it's the power
     * key, set to end calls, beside a real call key.
     */
    static boolean hangUpKey(Context c) {
        if (hangUpKeyForTests != null) return hangUpKeyForTests;
        try {
            return KeyCharacterMap.deviceHasKey(KeyEvent.KEYCODE_ENDCALL) || KeyCharacterMap.deviceHasKey(KeyEvent.KEYCODE_CALL) && powerEnds(c);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Whether the power key ends calls: on most phones a setting under accessibility, off until somebody wants it. */
    static boolean powerEnds(Context c) {
        try {
            return Settings.Secure.getInt(c.getContentResolver(), "incall_power_button_behavior", 1) == 2;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** What Android wants asked before Paigr may look at its own account, or start a call in the Phone app. */
    static final String[] PERMISSIONS = { Manifest.permission.READ_PHONE_STATE, Manifest.permission.CALL_PHONE };

    boolean permitted() {
        for (String p : PERMISSIONS) if (calls.app.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    /** Turned on here, and by the person in Android's calling accounts. */
    boolean on() {
        return calls.prefs.phoneApp() && enabled();
    }

    boolean enabled() {
        if (!permitted() || telecom() == null) return false;
        try {
            return telecom().getCallCapablePhoneAccounts().contains(handle(calls.app));
        } catch (RuntimeException e) {
            return false;
        }
    }

    void setOn(boolean on) {
        calls.prefs.setPhoneApp(on);
        TelecomManager t = telecom();
        if (t == null) return;
        if (on) {
            register();
            return;
        }
        try {
            t.unregisterPhoneAccount(handle(calls.app));
        } catch (RuntimeException e) {
            Log.w(TAG, "the calling account stays: " + e);
        }
    }

    private void register() {
        TelecomManager t = telecom();
        if (t == null) return;
        try {
            t.registerPhoneAccount(PhoneAccount.builder(handle(calls.app), "Paigr")
                    .setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
                    .setShortDescription("Calls through your relay phone")
                    .setHighlightColor(Ui.BRAND.base)
                    .setIcon(Icon.createWithResource(calls.app, R.mipmap.ic_launcher))
                    .setSupportedUriSchemes(Arrays.asList(PhoneAccount.SCHEME_TEL, PhoneAccount.SCHEME_VOICEMAIL))
                    .build());
        } catch (RuntimeException e) {
            Log.w(TAG, "no calling account: " + e);
        }
    }

    /** Android's own list of calling accounts, where the person turns Paigr's on. */
    static Intent settings() {
        return new Intent(TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS);
    }

    String about() {
        return (!possible() ? "none" : !calls.prefs.phoneApp() ? "off" : !permitted() ? "not permitted" : enabled() ? "on" : "not turned on in Android")
                + (hangUpKey(calls.app) ? ", this phone has a hang-up key" : "");
    }

    // ------------------------------------------------------------------ calls, to the Phone app

    /**
     * Hands a call that's coming in to the Phone app. False when it isn't set up; `otherwise` runs when it was and
     * Android didn't take the call after all.
     */
    boolean rings(Handset.State s, Runnable otherwise) {
        return on() && offer(s.call, s.num, s.name, otherwise);
    }

    private boolean offer(String id, String num, String name, Runnable otherwise) {
        Bundle b = new Bundle();
        b.putString(EXTRA_ID, id);
        if (!num.isEmpty()) b.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Uri.fromParts(PhoneAccount.SCHEME_TEL, num, null));
        try {
            offered.add(id);
            telecom().addNewIncomingCall(handle(calls.app), b);
        } catch (RuntimeException e) {
            offered.remove(id);
            Log.w(TAG, "the Phone app can't take it: " + e);
            return false;
        }
        calls.main.postDelayed(() -> {
            if (PhoneLine.has(id) || !offered.remove(id)) return;
            otherwise.run();
        }, PATIENCE_MS);
        return true;
    }

    /** Android won't show this one: another call is in the way, or its settings are. */
    void wontTake(String id) {
        offered.remove(id);
        calls.refusedByPhoneApp(id);
    }

    /** Starts a call in the Phone app, when calls are there. False when Paigr's own screen is to do it. */
    boolean dial(String num, int sim) {
        if (num.isEmpty() || !on()) return false;
        Bundle b = new Bundle(), more = new Bundle();
        b.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle(calls.app));
        more.putInt("sim", sim);
        b.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, more);
        try {
            telecom().placeCall("voicemail".equals(num) ? Uri.fromParts(PhoneAccount.SCHEME_VOICEMAIL, "", null) : Uri.fromParts(PhoneAccount.SCHEME_TEL, num, null), b);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "the Phone app didn't start it: " + e);
            return false;
        }
    }

    static String newCall() {
        return Wire.newCall();
    }

    /** Something about the call changed: the Phone app shows it, and hears of a second one. */
    void changed(Handset.State s) {
        PhoneLine.changed(s);
        if (!s.busy()) offered.clear();
        if (s.waiting != null && calls.shownElsewhere() && !PhoneLine.has(s.waiting.id) && !offered.contains(s.waiting.id)) {
            offer(s.waiting.id, s.waiting.num, s.waiting.name, () -> { });
        }
    }
}
