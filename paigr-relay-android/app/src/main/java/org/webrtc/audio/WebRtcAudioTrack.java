package org.webrtc.audio;

import android.os.Process;

import org.webrtc.CalledByNative;

import java.nio.ByteBuffer;

/** What the call library plays to: the caller's ear (LineAudio). Its native side calls these methods by name. */
class WebRtcAudioTrack {
    private final LineAudio.Line line;
    private long nativeAudioTrack;
    private ByteBuffer frame;
    private volatile Loop loop;

    WebRtcAudioTrack(LineAudio.Line line) {
        this.line = line;
    }

    private final class Loop extends Thread {
        volatile boolean running = true;

        Loop() {
            super("call-speak");
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            while (running) {
                nativeGetPlayoutData(nativeAudioTrack, frame.capacity());
                frame.clear();
                line.speak(frame);
            }
        }
    }

    @CalledByNative
    public void setNativeAudioTrack(long nativeAudioTrack) {
        this.nativeAudioTrack = nativeAudioTrack;
    }

    @CalledByNative
    private int initPlayout(int sampleRate, int channels, double bufferSizeFactor) {
        frame = ByteBuffer.allocateDirect(sampleRate / 100 * channels * 2);
        nativeCacheDirectBufferAddress(nativeAudioTrack, frame);
        return frame.capacity();
    }

    @CalledByNative
    private boolean startPlayout() {
        loop = new Loop();
        loop.start();
        return true;
    }

    @CalledByNative
    private boolean stopPlayout() {
        Loop l = loop;
        loop = null;
        if (l != null) WebRtcAudioRecord.end(l, () -> l.running = false);
        return true;
    }

    // The call's volume is the phone's business, not the library's.

    @CalledByNative
    private int getStreamMaxVolume() {
        return 1;
    }

    @CalledByNative
    private boolean setStreamVolume(int volume) {
        return true;
    }

    @CalledByNative
    private int getStreamVolume() {
        return 1;
    }

    @CalledByNative
    private int GetPlayoutUnderrunCount() {
        return 0;
    }

    @CalledByNative
    private int getBufferSizeInFrames() {
        return frame == null ? 0 : frame.capacity() / 2;
    }

    @CalledByNative
    private int getInitialBufferSizeInFrames() {
        return getBufferSizeInFrames();
    }

    private static native void nativeCacheDirectBufferAddress(long nativeAudioTrackJni, ByteBuffer byteBuffer);

    private static native void nativeGetPlayoutData(long nativeAudioTrackJni, int bytes);
}
