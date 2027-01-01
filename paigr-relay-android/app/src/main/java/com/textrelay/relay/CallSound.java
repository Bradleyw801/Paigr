package com.textrelay.relay;

import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import org.webrtc.audio.LineAudio;

import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * The sound of the call this phone is in, as the call library takes it (LineAudio): from the helper's socket while a
 * call's sound is open, silence otherwise. There are two ways to a call's sound and no phone says which one works, so
 * this listens: a way that stays dead silent in a live call is given up for the other, and the one that carried a
 * voice is the one to start with next time.
 */
final class CallSound implements Switchboard.Sound, LineAudio.Line {
    /** The helper (CallShell), or a stand-in in the tests. */
    interface Helper {
        /**
         * The call's sound, one way (CallTap.DIRECT or REDIRECT), or an exception that says why not. Its reads and
         * writes give up by themselves after a moment: this app isn't allowed to set that on the shell's socket.
         */
        FileDescriptor open(int way) throws Exception;

        void close();
    }

    /** What this phone has learned about itself (Prefs). */
    interface Memory {
        int way();

        void remember(int way);
    }

    static final int DIRECT = 1, REDIRECT = 2;
    /** Louder than this is a sound, not a line's own noise. */
    private static final int SOMETHING = 200;
    /** A live call this long without one sound, not even noise, isn't being heard; on a way that has carried a voice before, longer. */
    static final long SILENT_MS = 4_000, SILENT_KNOWN_MS = 12_000;
    private static final int TRIES = 10;

    private final ScheduledExecutorService exec;
    private final ExecutorService opener = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "call-sound");
        t.setDaemon(true);
        return t;
    });
    private final Helper helper;
    private final Memory memory;
    private final Runnable changed;

    private volatile Tap tap;
    private boolean wanted, opening, live;
    private long liveSince;
    private int tries, way;
    /** How often this call's sound moved over because of silence: to the other way, and back, and that's all. */
    private int silences;
    private String state = "";
    volatile String problem = "";

    /** One opening of the sound, and what has come through it. */
    private static final class Tap {
        final FileDescriptor fd;
        final int way;
        final Semaphore frames = new Semaphore(0);
        volatile int heard, loudest;
        volatile boolean ended;

        Tap(FileDescriptor fd, int way) {
            this.fd = fd;
            this.way = way;
        }
    }

    /** @param changed called on `exec` when state() or heard() is something else */
    CallSound(ScheduledExecutorService exec, Helper helper, Memory memory, Runnable changed) {
        this.exec = exec;
        this.helper = helper;
        this.memory = memory;
        this.changed = changed;
    }

    // ------------------------------------------------------------------ opening and closing, on `exec`

    @Override
    public void open() {
        if (wanted) return;
        wanted = true;
        tries = 0;
        silences = 0;
        way = memory.way() == REDIRECT && Build.VERSION.SDK_INT >= 33 ? REDIRECT : DIRECT;
        say("opening");
        begin();
    }

    @Override
    public void close() {
        wanted = false;
        live = false;
        letGo();
        opener.execute(helper::close);
        say("");
    }

    @Override
    public void live(boolean on) {
        if (on && !live) {
            liveSince = System.nanoTime();
            exec.schedule(this::listenFor, patience(), TimeUnit.MILLISECONDS);
        }
        live = on;
    }

    @Override
    public void retry() {
        if (!wanted || opening) return;
        other();
        memory.remember(way);
        tries = 0;
        letGo();
        say("opening");
        begin();
    }

    @Override
    public String state() {
        return state;
    }

    @Override
    public boolean heard() {
        Tap t = tap;
        return t != null && t.heard >= 3;
    }

    private void say(String s) {
        if (state.equals(s)) return;
        state = s;
        changed.run();
    }

    private void other() {
        way = way == DIRECT && Build.VERSION.SDK_INT >= 33 ? REDIRECT : DIRECT;
    }

    private void letGo() {
        Tap t = tap;
        tap = null;
        if (t != null) end(t);
    }

    private void end(Tap t) {
        if (t.ended) return;
        t.ended = true;
        try {
            Os.shutdown(t.fd, OsConstants.SHUT_RDWR);
        } catch (ErrnoException | RuntimeException ignored) {
            // the other side closed first
        }
        // Closed a moment later: a sound thread may still be inside a call on it.
        exec.schedule(() -> {
            try {
                Os.close(t.fd);
            } catch (ErrnoException | RuntimeException ignored) {
                // closed
            }
        }, 500, TimeUnit.MILLISECONDS);
    }

    private void begin() {
        if (opening || !wanted) return;
        opening = true;
        int now = way;
        opener.execute(() -> {
            FileDescriptor fd = null;
            String why = "";
            try {
                fd = helper.open(now);
            } catch (Exception e) {
                why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            }
            FileDescriptor got = why.isEmpty() ? fd : null;
            String said = why;
            exec.execute(() -> opened(got, now, said));
        });
    }

    private void opened(FileDescriptor fd, int got, String why) {
        opening = false;
        if (fd != null) {
            Tap t = new Tap(fd, got);
            if (!wanted || got != way) {
                end(t);
                if (wanted) begin();
                return;
            }
            problem = "";
            tap = t;
            say("ok");
            if (live) exec.schedule(this::listenFor, patience(), TimeUnit.MILLISECONDS);
            return;
        }
        problem = (got == REDIRECT ? "redirect: " : "direct: ") + why;
        Log.w("PaigrCalls", "no sound yet, " + problem);
        if (!wanted) return;
        other();
        if (++tries >= TRIES) {
            say("none");
            return;
        }
        // Android takes a moment to put the phone in a call; the ways take turns until one opens.
        exec.schedule(this::begin, tries < 2 ? 150 : 700, TimeUnit.MILLISECONDS);
    }

    private long patience() {
        return memory.way() == way ? SILENT_KNOWN_MS : SILENT_MS;
    }

    /** A while into a live call: has anything at all come through? */
    private void listenFor() {
        Tap t = tap;
        if (!wanted || !live || t == null) return;
        if ((System.nanoTime() - liveSince) / 1_000_000 < patience() - 50) return;
        if (t.loudest > 0) {
            if (t.heard >= 3 && memory.way() != t.way) memory.remember(t.way);
            return;
        }
        if (silences >= 2) return;   // both are silent: it's the caller who says nothing, or there is no way here
        silences++;
        problem = "silent";
        other();
        if (way == t.way) return;   // the only one this phone has
        letGo();
        say("opening");
        begin();
    }

    /** The socket ended under a live call: opened again, a few times at most. */
    private void broke(Tap t) {
        if (t.ended) return;
        exec.execute(() -> {
            if (tap != t) return;
            letGo();
            if (!wanted) return;
            if (++tries >= TRIES) {
                say("none");
                return;
            }
            say("opening");
            exec.schedule(this::begin, 300, TimeUnit.MILLISECONDS);
        });
    }

    // ------------------------------------------------------------------ the sound itself, on the call library's two threads

    private long nextIn, nextOut;

    @Override
    public void listen(ByteBuffer frame) {
        Tap t = tap;
        if (t != null && !t.ended) {
            try {
                frame.clear();
                int n = Os.read(t.fd, frame);
                if (n == frame.capacity()) {
                    measure(t, frame);
                    t.frames.release();
                    nextIn = 0;
                    return;
                }
                if (n <= 0) broke(t);
            } catch (ErrnoException e) {
                if (e.errno != OsConstants.EAGAIN) broke(t);   // nothing for a while isn't the end of it
            } catch (java.io.IOException e) {
                broke(t);
            }
        }
        for (int i = 0; i + 1 < frame.capacity(); i += 2) frame.putShort(i, (short) 0);
        nextIn = pace(nextIn);
    }

    /** Plays at the pace the line is heard at: both directions keep the phone network's own time. */
    @Override
    public void speak(ByteBuffer frame) {
        Tap t = tap;
        if (t != null && !t.ended) {
            try {
                if (t.frames.availablePermits() > 6) t.frames.drainPermits();
                t.frames.tryAcquire(20, TimeUnit.MILLISECONDS);
                frame.clear();
                Os.write(t.fd, frame);
                nextOut = 0;
                return;
            } catch (ErrnoException e) {
                if (e.errno == OsConstants.EAGAIN) return;   // the helper is busy: this much is lost
                broke(t);
            } catch (java.io.IOException e) {
                broke(t);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        nextOut = pace(nextOut);
    }

    /** Ten milliseconds, kept by the clock rather than by adding up sleeps. */
    private static long pace(long next) {
        long now = System.nanoTime();
        if (next < now - 50_000_000L || next > now + 50_000_000L) next = now;
        next += 10_000_000L;
        long wait = next - now;
        if (wait > 0) {
            try {
                Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return next;
    }

    private void measure(Tap t, ByteBuffer frame) {
        ByteBuffer whole = frame.duplicate();
        whole.clear();
        ShortBuffer s = whole.order(ByteOrder.nativeOrder()).asShortBuffer();
        int p = 0;
        while (s.hasRemaining()) p = Math.max(p, Math.abs(s.get()));
        if (p > t.loudest) t.loudest = p;
        if (p > SOMETHING && t.heard < 1_000_000 && ++t.heard == 3) exec.execute(changed);
    }
}
