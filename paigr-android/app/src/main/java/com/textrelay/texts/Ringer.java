package com.textrelay.texts;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

/**
 * The sounds around a call: this phone's own ringtone and its buzz while one comes in, the ringing tone a caller
 * hears until the line has one of its own, a key's tone, and a short one at the end. Played as what they are, so the
 * ringer switch, the volumes and Do Not Disturb treat them like any call's. On the main thread.
 */
final class Ringer {
    private static final String TAG = "PaigrCalls";
    private static final long[] BUZZ = { 0, 900, 1100 };

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Ringtone tune;
    private boolean buzzing;
    private ToneGenerator line;
    private boolean ringback;

    Ringer(Context context) {
        this.context = context;
    }

    // ------------------------------------------------------------------ a call coming in

    /** @param quietly only the buzz, and only if the phone buzzes for calls at all: another call is on */
    void ring(boolean quietly) {
        stop();
        AudioManager audio = context.getSystemService(AudioManager.class);
        int mode = audio != null ? audio.getRingerMode() : AudioManager.RINGER_MODE_NORMAL;
        if (mode == AudioManager.RINGER_MODE_NORMAL && !quietly) play();
        if (mode != AudioManager.RINGER_MODE_SILENT) buzz(mode == AudioManager.RINGER_MODE_VIBRATE || quietly);
    }

    private void play() {
        try {
            Uri uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE);
            if (uri == null) return;   // the person chose no ringtone
            tune = RingtoneManager.getRingtone(context, uri);
            if (tune == null) tune = RingtoneManager.getRingtone(context, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION));
            if (tune == null) return;
            tune.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            tune.setLooping(true);
            tune.play();
        } catch (RuntimeException e) {
            Log.w(TAG, "no ringtone: " + e);
            tune = null;
        }
    }

    /** With the tune only when the phone is set to buzz along; by itself when it's all there is. */
    private void buzz(boolean alone) {
        if (!alone && android.provider.Settings.System.getInt(context.getContentResolver(), "vibrate_when_ringing", 1) == 0) return;
        Vibrator v = context.getSystemService(Vibrator.class);
        if (v == null || !v.hasVibrator()) return;
        try {
            VibrationEffect e = VibrationEffect.createWaveform(BUZZ, 1);
            if (Build.VERSION.SDK_INT >= 33) v.vibrate(e, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE));
            else v.vibrate(e, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
            buzzing = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "no buzz: " + e);
        }
    }

    boolean ringing() {
        return tune != null || buzzing;
    }

    void stop() {
        if (tune != null) {
            try {
                tune.stop();
            } catch (RuntimeException ignored) {
                // it had ended
            }
            tune = null;
        }
        if (buzzing) {
            buzzing = false;
            Vibrator v = context.getSystemService(Vibrator.class);
            if (v != null) v.cancel();
        }
    }

    // ------------------------------------------------------------------ in a call

    private ToneGenerator line() {
        if (line == null) {
            try {
                line = new ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70);
            } catch (RuntimeException e) {
                Log.w(TAG, "no tones: " + e);
            }
        }
        return line;
    }

    /** The tone that says it's ringing at the other end, for as long as the line brings none. */
    void ringback(boolean on) {
        if (on == ringback) return;
        ringback = on;
        ToneGenerator t = line();
        if (t == null) return;
        if (on) t.startTone(ToneGenerator.TONE_SUP_RINGTONE);
        else t.stopTone();
    }

    /** Somebody else is calling too. */
    void waiting() {
        ToneGenerator t = line();
        if (t != null) t.startTone(ToneGenerator.TONE_SUP_CALL_WAITING, 900);
    }

    /** A key's own tone in this phone's ear: the line doesn't send it back. */
    void key(char k) {
        ToneGenerator t = line();
        int tone = k >= '0' && k <= '9' ? ToneGenerator.TONE_DTMF_0 + (k - '0') : k == '*' ? ToneGenerator.TONE_DTMF_S : k == '#' ? ToneGenerator.TONE_DTMF_P : -1;
        if (t != null && tone >= 0) t.startTone(tone, 130);
    }

    /** How a call ended, for an ear that isn't looking: busy, no way through, or simply over. */
    void over(String why) {
        ringback = false;
        ToneGenerator t = line();
        if (t == null) return;
        switch (why) {
            case "busy":
            case "line": t.startTone(ToneGenerator.TONE_SUP_BUSY, 1600); break;
            case "over":
            case "moved": t.startTone(ToneGenerator.TONE_PROP_PROMPT, 200); break;
            case "declined":
            case "elsewhere":
            case "home":
            case "missed": break;
            default: t.startTone(ToneGenerator.TONE_SUP_CONGESTION, 1000); break;
        }
        ToneGenerator last = line;
        line = null;
        main.postDelayed(last::release, 2_000);
    }
}
