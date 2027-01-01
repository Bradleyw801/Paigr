package org.webrtc.audio;

import android.os.Process;

import org.webrtc.CalledByNative;

import java.nio.ByteBuffer;

/** What the call library records from: the caller's voice (LineAudio). Its native side calls these methods by name. */
class WebRtcAudioRecord {
    private final LineAudio.Line line;
    private long nativeAudioRecord;
    private ByteBuffer frame;
    private volatile Loop loop;

    WebRtcAudioRecord(LineAudio.Line line) {
        this.line = line;
    }

    private final class Loop extends Thread {
        volatile boolean running = true;

        Loop() {
            super("call-listen");
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            while (running) {
                frame.clear();
                line.listen(frame);
                if (running) nativeDataIsRecorded(nativeAudioRecord, frame.capacity(), 0);
            }
        }
    }

    @CalledByNative
    public void setNativeAudioRecord(long nativeAudioRecord) {
        this.nativeAudioRecord = nativeAudioRecord;
    }

    @CalledByNative
    private int initRecording(int sampleRate, int channels) {
        int frames = sampleRate / 100;
        frame = ByteBuffer.allocateDirect(frames * channels * 2);
        nativeCacheDirectBufferAddress(nativeAudioRecord, frame);
        return frames;
    }

    @CalledByNative
    private boolean startRecording() {
        loop = new Loop();
        loop.start();
        return true;
    }

    @CalledByNative
    private boolean stopRecording() {
        Loop l = loop;
        loop = null;
        if (l != null) end(l, () -> l.running = false);
        return true;
    }

    /** Stops a loop and waits for it: the native side takes its buffer away right after. */
    static void end(Thread t, Runnable stop) {
        stop.run();
        boolean interrupted = false;
        while (t.isAlive()) {
            try {
                t.join(3_000);
                if (t.isAlive()) break;   // stuck in a dead call's sound; it ends with the call
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    // There is no microphone, so nothing to cancel echo or noise in.

    @CalledByNative
    boolean isAcousticEchoCancelerSupported() {
        return false;
    }

    @CalledByNative
    boolean isNoiseSuppressorSupported() {
        return false;
    }

    @CalledByNative
    boolean isAudioConfigVerified() {
        return false;
    }

    @CalledByNative
    boolean isAudioSourceMatchingRecordingSession() {
        return false;
    }

    @CalledByNative
    private boolean enableBuiltInAEC(boolean enable) {
        return false;
    }

    @CalledByNative
    private boolean enableBuiltInNS(boolean enable) {
        return false;
    }

    @CalledByNative
    boolean isBuiltInAECRequested() {
        return false;
    }

    @CalledByNative
    boolean hasBuiltInAEC() {
        return false;
    }

    @CalledByNative
    boolean isBuiltInAECEnabled() {
        return false;
    }

    @CalledByNative
    boolean isBuiltInNSRequested() {
        return false;
    }

    @CalledByNative
    boolean hasBuiltInNS() {
        return false;
    }

    @CalledByNative
    boolean isBuiltInNSEnabled() {
        return false;
    }

    private native void nativeCacheDirectBufferAddress(long nativeAudioRecordJni, ByteBuffer byteBuffer);

    private native void nativeDataIsRecorded(long nativeAudioRecordJni, int bytes, long captureTimestampNs);
}
