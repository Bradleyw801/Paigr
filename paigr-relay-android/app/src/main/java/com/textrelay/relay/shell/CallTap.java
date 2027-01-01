package com.textrelay.relay.shell;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructTimeval;
import android.util.Log;

import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;

/**
 * The sound of the phone call this phone is in, both ways, on one socket: the caller's voice comes out of it, and what
 * is written to it goes to the caller. Nothing is kept: a packet is ten milliseconds, and it's gone once it's passed on.
 */
final class CallTap {
    /** What the caller says from the phone's own voice path, and sound played into it. Works on most phones. */
    static final int DIRECT = 1;
    /** Android's call redirection (13 and later), for phones where the direct way is silent. */
    static final int REDIRECT = 2;

    private static final int RATE = 16_000;
    private static final int FRAME = RATE / 100 * 2;
    /** How long the app's sound threads wait for this end before they look around. */
    static final long PATIENCE_MS = 200;
    private static final int DONT_WAIT = 0x40;   // MSG_DONTWAIT, which OsConstants leaves out
    /** More than this many packets waiting to be played is delay the caller would hear: the oldest go. */
    private static final int BEHIND = 8, CATCH_UP_TO = 3;

    private final AudioRecord in;
    private final AudioTrack out;
    private final int way;
    private FileDescriptor mine;
    private volatile boolean running;
    private volatile long framesIn, framesOut, dropped;
    private volatile int peakIn, peakOut;
    private volatile String ended = "";

    private CallTap(AudioRecord in, AudioTrack out, int way) {
        this.in = in;
        this.out = out;
        this.way = way;
    }

    /** Opens the sound one way, or says why it can't be had that way. */
    static CallTap open(Context context, int way) throws IOException {
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) throw new IOException("no audio service");
        AudioRecord in = null;
        AudioTrack out = null;
        try {
            if (way == REDIRECT) {
                if (Build.VERSION.SDK_INT < 33) throw new IOException("needs Android 13");
                if (!Boolean.TRUE.equals(call(audio, "isPstnCallAudioInterceptable"))) throw new IOException("this phone doesn't redirect calls");
                in = (AudioRecord) call(audio, "getCallDownlinkExtractionAudioRecord", format(AudioFormat.CHANNEL_IN_MONO));
                out = (AudioTrack) call(audio, "getCallUplinkInjectionAudioTrack", format(AudioFormat.CHANNEL_OUT_MONO));
            } else {
                AudioDeviceInfo line = null;
                for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) if (d.getType() == AudioDeviceInfo.TYPE_TELEPHONY) line = d;
                if (line == null) throw new IOException("no way to play into a call");
                in = listener(context);
                out = speaker(context);
                if (!out.setPreferredDevice(line)) throw new IOException("the call takes no sound");
            }
            if (in == null || in.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("the caller can't be heard");
            if (out == null || out.getState() != AudioTrack.STATE_INITIALIZED) throw new IOException("the caller can't hear");
            in.startRecording();
            if (in.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IOException("listening didn't start");
            out.write(new byte[FRAME * 2], 0, FRAME * 2, AudioTrack.WRITE_NON_BLOCKING);   // a little ahead, so a late packet isn't a gap
            out.play();
            if (out.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) throw new IOException("speaking didn't start");
            return new CallTap(in, out, way);
        } catch (IOException | RuntimeException e) {
            if (in != null) in.release();
            if (out != null) out.release();
            throw e instanceof IOException ? (IOException) e : new IOException(e.toString(), e);
        }
    }

    private static AudioFormat format(int channel) {
        return new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(channel).build();
    }

    private static Object call(AudioManager audio, String method, AudioFormat... format) throws IOException {
        try {
            return format.length == 0 ? AudioManager.class.getMethod(method).invoke(audio)
                    : AudioManager.class.getMethod(method, AudioFormat.class).invoke(audio, format[0]);
        } catch (InvocationTargetException e) {
            throw new IOException(String.valueOf(e.getCause()), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IOException("this Android has no " + method, e);
        }
    }

    @SuppressLint("MissingPermission")   // the shell user's, not this app's
    private static AudioRecord listener(Context context) {
        int least = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int size = Math.max(least, FRAME * 8);
        try {
            AudioRecord.Builder b = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                    .setAudioFormat(format(AudioFormat.CHANNEL_IN_MONO)).setBufferSizeInBytes(size);
            if (Build.VERSION.SDK_INT >= 31) b.setContext(context);
            return b.build();
        } catch (NullPointerException e) {
            // Some makers' builder wants a real app's context; the plain constructor asks for none.
            return new AudioRecord(MediaRecorder.AudioSource.VOICE_DOWNLINK, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size);
        }
    }

    private static AudioTrack speaker(Context context) {
        int least = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(format(AudioFormat.CHANNEL_OUT_MONO))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(Math.max(least, FRAME * 6));
        if (Build.VERSION.SDK_INT >= 34) b.setContext(context);
        return b.build();
    }

    /** Starts passing sound, and hands over the other end of the socket. */
    ParcelFileDescriptor start() throws IOException {
        mine = new FileDescriptor();
        FileDescriptor theirs = new FileDescriptor();
        ParcelFileDescriptor handed;
        try {
            Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_SEQPACKET, 0, mine, theirs);   // a packet stays a packet
            // Set here: Android lets an app read and write a socket the shell made, and change nothing about it.
            Os.setsockoptTimeval(theirs, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(PATIENCE_MS));
            Os.setsockoptTimeval(theirs, OsConstants.SOL_SOCKET, OsConstants.SO_SNDTIMEO, StructTimeval.fromMillis(PATIENCE_MS));
            handed = ParcelFileDescriptor.dup(theirs);
            Os.close(theirs);
        } catch (ErrnoException e) {
            close("no socket: " + e.getMessage());
            throw new IOException(e);
        }
        running = true;
        new Thread(this::listen, "tap-listen").start();
        new Thread(this::speak, "tap-speak").start();
        return handed;
    }

    boolean isOpen() {
        return running;
    }

    /** The caller's voice, to the socket. */
    private void listen() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] frame = new byte[FRAME];
        String why = "";
        int at = 0;
        while (running) {
            int n = in.read(frame, at, FRAME - at, AudioRecord.READ_BLOCKING);
            if (n <= 0) {
                why = "listening stopped (" + n + ")";
                break;
            }
            at += n;
            if (at < FRAME) continue;
            at = 0;
            framesIn++;
            peakIn = Math.max(peakIn, peak(frame, FRAME));
            try {
                Os.sendto(mine, frame, 0, FRAME, DONT_WAIT, null, 0);
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EAGAIN) dropped++;   // nobody is taking it: old sound is no use to them later
                else {
                    why = "the app closed it";
                    break;
                }
            } catch (java.net.SocketException e) {
                why = "the app closed it";
                break;
            }
        }
        close(why);
    }

    /** The socket, to the caller's ear. */
    private void speak() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[][] waiting = new byte[BEHIND + 1][FRAME];
        String why = "";
        while (running) {
            int n;
            try {
                n = Os.read(mine, waiting[0], 0, FRAME);
                if (n != FRAME) {
                    why = "the app closed it";
                    break;
                }
                int queued = 1;
                while (queued <= BEHIND) {
                    try {
                        if (Os.recvfrom(mine, waiting[queued], 0, FRAME, DONT_WAIT, null) != FRAME) break;
                        queued++;
                    } catch (ErrnoException none) {
                        break;
                    } catch (java.net.SocketException none) {
                        break;
                    }
                }
                int from = queued > BEHIND ? queued - CATCH_UP_TO : 0;
                dropped += from;
                for (int i = from; i < queued; i++) {
                    int w = out.write(waiting[i], 0, FRAME, AudioTrack.WRITE_BLOCKING);
                    if (w < 0) throw new IOException("speaking stopped (" + w + ")");
                    framesOut++;
                    peakOut = Math.max(peakOut, peak(waiting[i], FRAME));
                }
            } catch (ErrnoException | IOException e) {
                why = e.getMessage();
                break;
            }
        }
        close(why);
    }

    static int peak(byte[] b, int n) {
        int p = 0;
        for (int i = 0; i + 1 < n; i += 2) p = Math.max(p, Math.abs((short) ((b[i] & 255) | b[i + 1] << 8)));
        return p;
    }

    synchronized void close(String why) {
        if (mine == null) return;
        running = false;
        if (ended.isEmpty()) ended = why;
        FileDescriptor fd = mine;
        mine = null;
        try {
            Os.shutdown(fd, OsConstants.SHUT_RDWR);
        } catch (ErrnoException ignored) {
            // gone already
        }
        try {
            in.stop();
            out.pause();
            out.flush();
        } catch (IllegalStateException ignored) {
            // the call took them along
        }
        in.release();
        out.release();
        // Closed a moment later: a thread may still be inside a call on it, and the number would be handed out again.
        new Thread(() -> {
            android.os.SystemClock.sleep(500);
            try {
                Os.close(fd);
            } catch (ErrnoException ignored) {
                // closed
            }
        }, "tap-close").start();
        Log.i(CallShell.TAG, "closed: " + about());
    }

    /** Figures only, never sound. */
    String about() {
        return "way=" + (way == REDIRECT ? "redirect" : "direct") + " in=" + framesIn + " loudest=" + peakIn + " out=" + framesOut
                + " loudest=" + peakOut + " dropped=" + dropped + (ended.isEmpty() ? "" : " ended=" + ended);
    }
}
