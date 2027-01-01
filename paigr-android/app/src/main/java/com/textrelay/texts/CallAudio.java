package com.textrelay.texts;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Where a call's sound goes on this phone: the earpiece, the speaker, or what's plugged in or connected to it. A
 * headset gets the call by itself; the person's own choice stands until what they chose is gone. On the main thread.
 */
final class CallAudio {
    private static final String TAG = "PaigrCalls";

    enum Route { EARPIECE, SPEAKER, HEADSET, BLUETOOTH }

    private final Context context;
    private final AudioManager audio;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed;
    private AudioFocusRequest focus;
    private boolean on, sco;
    private int scoTries;
    private Route chosen, now = Route.EARPIECE;
    private String headsetName = "";
    /** What there was the last time Android was asked. It can take its time while a call's sound is set up, so the screens read this. */
    private List<Route> there;

    /** @param changed the routes there are, or the one in use, changed */
    CallAudio(Context context, Runnable changed) {
        this.context = context;
        this.changed = changed;
        audio = context.getSystemService(AudioManager.class);
    }

    void begin() {
        if (on || audio == null) return;
        on = true;
        chosen = null;
        try {
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener(f -> { }, main).build();
            audio.requestAudioFocus(focus);
            audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audio.registerAudioDeviceCallback(devices, main);
            context.registerReceiver(scoState, new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED));
        } catch (RuntimeException e) {
            Log.w(TAG, "the sound's setup: " + e);
        }
        settle();
    }

    void end() {
        if (!on || audio == null) return;
        on = false;
        try {
            audio.unregisterAudioDeviceCallback(devices);
            context.unregisterReceiver(scoState);
            if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice();
            else {
                if (sco) stopSco();
                audio.setSpeakerphoneOn(false);
            }
            audio.setMode(AudioManager.MODE_NORMAL);
            if (focus != null) audio.abandonAudioFocusRequest(focus);
        } catch (RuntimeException e) {
            Log.w(TAG, "the sound's end: " + e);
        }
        focus = null;
        now = Route.EARPIECE;
    }

    /** What there is, the quiet ones first. */
    List<Route> routes() {
        if (there == null) look();
        return there;
    }

    /** Asks Android what there is now. */
    private List<AudioDeviceInfo> look() {
        List<Route> out = new ArrayList<>();
        List<AudioDeviceInfo> all = new ArrayList<>();
        boolean ear = false, wired = false, blue = false;
        headsetName = "";
        if (audio != null) {
            if (Build.VERSION.SDK_INT >= 31) all.addAll(audio.getAvailableCommunicationDevices());
            else java.util.Collections.addAll(all, audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS));
            for (AudioDeviceInfo d : all) {
                Route r = routeOf(d.getType());
                if (r == Route.EARPIECE) ear = true;
                else if (r == Route.HEADSET) wired = true;
                else if (r == Route.BLUETOOTH) {
                    blue = true;
                    headsetName = String.valueOf(d.getProductName());
                }
            }
        }
        if (blue) out.add(Route.BLUETOOTH);
        if (wired) out.add(Route.HEADSET);
        else if (ear) out.add(Route.EARPIECE);
        out.add(Route.SPEAKER);
        there = out;
        return all;
    }

    private static Route routeOf(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return Route.EARPIECE;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return Route.SPEAKER;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_USB_HEADSET: return Route.HEADSET;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case 26:   // TYPE_BLE_HEADSET
            case AudioDeviceInfo.TYPE_HEARING_AID: return Route.BLUETOOTH;
            default: return null;
        }
    }

    Route route() {
        return now;
    }

    /** What the connected headset calls itself. */
    String headset() {
        return headsetName;
    }

    void choose(Route r) {
        chosen = r;
        settle();
    }

    /** The speaker button, where there's nothing else to choose from: speaker, and back. */
    void speaker(boolean loud) {
        chosen = loud ? Route.SPEAKER : null;
        settle();
    }

    /** The person's choice while it's there, else the first of what there is. */
    private void settle() {
        if (!on || audio == null) return;
        List<AudioDeviceInfo> all = look();
        if (chosen != null && !there.contains(chosen)) chosen = null;
        Route to = chosen != null ? chosen : there.get(0);
        try {
            if (Build.VERSION.SDK_INT >= 31) device(to, all);
            else older(to);
        } catch (RuntimeException e) {
            Log.w(TAG, "the sound stays where it is: " + e);
        }
        now = to;
        changed.run();
    }

    private void device(Route to, List<AudioDeviceInfo> all) {
        if (Build.VERSION.SDK_INT < 31) return;
        for (AudioDeviceInfo d : all) {
            if (routeOf(d.getType()) != to) continue;
            if (audio.setCommunicationDevice(d)) return;
        }
        audio.clearCommunicationDevice();
    }

    private void older(Route to) {
        if (to == Route.BLUETOOTH) {
            audio.setSpeakerphoneOn(false);
            if (!sco) {
                sco = true;
                audio.startBluetoothSco();
                audio.setBluetoothScoOn(true);
            }
            return;
        }
        if (sco) stopSco();
        audio.setSpeakerphoneOn(to == Route.SPEAKER);
    }

    private void stopSco() {
        sco = false;
        audio.setBluetoothScoOn(false);
        audio.stopBluetoothSco();
    }

    private final AudioDeviceCallback devices = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            boolean headset = false;
            for (AudioDeviceInfo d : added) {
                Route r = routeOf(d.getType());
                if (r == Route.HEADSET || r == Route.BLUETOOTH) headset = true;
            }
            if (headset) chosen = null;   // just put on, or plugged in: that's what it's for
            settle();
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            settle();
        }
    };

    /** Android 11 and older drop a headset's sound link by themselves now and then. */
    private final BroadcastReceiver scoState = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int s = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR);
            if (s == AudioManager.SCO_AUDIO_STATE_CONNECTED) scoTries = 0;
            if (Build.VERSION.SDK_INT < 31 && on && sco && s == AudioManager.SCO_AUDIO_STATE_DISCONNECTED && ++scoTries <= 4) audio.startBluetoothSco();
        }
    };
}
