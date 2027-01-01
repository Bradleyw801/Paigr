package org.webrtc.audio;

import android.content.Context;
import android.media.AudioManager;

import org.webrtc.CalledByNative;

/** The sizes the call library's native side asks for before it opens its sound device: one frame each way (LineAudio). */
class WebRtcAudioManager {
    private WebRtcAudioManager() {}

    @CalledByNative
    static AudioManager getAudioManager(Context context) {
        return (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    }

    @CalledByNative
    static int getOutputBufferSize(Context context, AudioManager audioManager, int sampleRate, int numberOfOutputChannels) {
        return sampleRate / 100;
    }

    @CalledByNative
    static int getInputBufferSize(Context context, AudioManager audioManager, int sampleRate, int numberOfInputChannels) {
        return sampleRate / 100;
    }

    @CalledByNative
    private static boolean isLowLatencyOutputSupported(Context context) {
        return false;
    }

    @CalledByNative
    private static boolean isLowLatencyInputSupported(Context context) {
        return false;
    }
}
