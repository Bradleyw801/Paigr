package org.webrtc.audio;

import android.content.Context;
import android.media.AudioManager;

import org.webrtc.JniCommon;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * The call library's sound device on the relay phone, where sound comes from a phone call and goes into one instead
 * of a microphone and a speaker. WebRtcAudioRecord and WebRtcAudioTrack here stand in for the library's own classes of
 * those names (left out of the build, see paigr-calls/webrtc.gradle), which its native side drives by name.
 */
public final class LineAudio implements AudioDeviceModule {
    /** The two ends of the call, in frames of 10 ms: 16-bit mono at RATE. */
    public interface Line {
        /** Fills the buffer with what the caller says, taking as long as the frame lasts. */
        void listen(ByteBuffer frame);

        /** Plays the frame to the caller, taking as long as the frame lasts. */
        void speak(ByteBuffer frame);
    }

    public static final int RATE = 16_000;
    public static final int FRAME_BYTES = RATE / 100 * 2;

    private final Context context;
    private final WebRtcAudioRecord in;
    private final WebRtcAudioTrack out;
    private long module;

    public LineAudio(Context context, Line line) {
        this.context = context;
        this.in = new WebRtcAudioRecord(line);
        this.out = new WebRtcAudioTrack(line);
    }

    @Override
    public synchronized long getNative(long environment) {
        if (module == 0) {
            try {
                Method m = JavaAudioDeviceModule.class.getDeclaredMethod("nativeCreateAudioDeviceModule", Context.class, AudioManager.class,
                        WebRtcAudioRecord.class, WebRtcAudioTrack.class, long.class, int.class, int.class, boolean.class, boolean.class);
                m.setAccessible(true);
                module = (long) m.invoke(null, context, context.getSystemService(Context.AUDIO_SERVICE), in, out, environment, RATE, RATE, false, false);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("the call library changed", e);
            }
        }
        return module;
    }

    @Override
    public synchronized void release() {
        if (module != 0) JniCommon.nativeReleaseRef(module);
        module = 0;
    }

    @Override
    public void setSpeakerMute(boolean mute) {
    }

    @Override
    public void setMicrophoneMute(boolean mute) {
    }
}
