package com.textrelay.relay;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;

import com.textrelay.relay.shell.CallShell;
import com.textrelay.relay.shell.ICallShell;
import com.textrelay.relay.shell.ShellMain;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

import moe.shizuku.server.IRemoteProcess;
import moe.shizuku.server.IShizukuService;
import rikka.shizuku.Shizuku;

/**
 * This app's end of its helper (CallShell): finds Shizuku, asks it once for your permission, and has it run the helper.
 *
 * The helper is started as a plain command, and hands itself over when it's up (ShellMain, HelperDoor). When that
 * doesn't work it's started Shizuku's own way, as a "user service"; that one alone isn't enough, since it fails on
 * phones by several makers. Everything here happens on the main thread unless it says otherwise.
 */
final class CallHelper implements CallSound.Helper {
    static final String SHIZUKU = "moe.shizuku.privileged.api";
    private static final int ASK = 71;

    /** Why there's no helper, as the screen and the devices tell it. */
    static final String MISSING = "shizuku_missing", STOPPED = "shizuku_stopped", ASKING = "shizuku_ask", OLD = "shizuku_old",
            STARTING = "starting", FAILED = "helper_failed", READY = "ready";

    /** How long a start may take before the other way is tried, and how long that one may take (tests shorten them). */
    static long COMMAND_MS = 30_000, SERVICE_MS = 30_000;
    /** And how long it may take, once it's there, to set up what calls need. */
    private static final long PREPARE_MS = 60_000;
    /** When nothing worked, it's all tried again this much later: there may be nobody near this phone. */
    static long AGAIN_MS = 300_000;

    private final Context context;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile ICallShell shell;
    private volatile String prepared = "", said = "", how = "";
    private volatile boolean running, binding, failed;
    private boolean watching;
    /** Which start this is: what an earlier one still has to say is no longer news. */
    private volatile int start;
    /** What the helper being waited for was told to say at the door; empty when none is. */
    private volatile String word = "";
    private volatile IRemoteProcess process;
    /** When the last helper came, and how many in a row ended soon after they did. */
    private long cameAt;
    private int falls;
    /** Something of this app's for the helper to watch: it ends when this app does. */
    private final Binder life = new Binder();

    CallHelper(Context context, Runnable changed) {
        this.context = context;
        this.changed = changed;
    }

    /** From here on, the helper runs whenever Shizuku does. */
    synchronized void start() {
        if (watching) {
            main.post(this::connect);
            return;
        }
        watching = true;
        main.post(() -> {
            Shizuku.addRequestPermissionResultListener((code, result) -> {
                if (code == ASK) connect();
            });
            Shizuku.addBinderDeadListener(() -> {
                running = binding = false;
                // A helper that's up goes on without Shizuku, until this app or the phone restarts.
                ICallShell s = shell;
                if (s != null && !s.asBinder().pingBinder()) shell = null;
                changed.run();
            });
            Shizuku.addBinderReceivedListenerSticky(() -> {
                running = true;
                failed = false;
                connect();
            });
        });
    }

    synchronized void stop() {
        main.post(() -> {
            ICallShell s = shell;
            if (s == null && !binding) return;
            start++;
            word = "";
            shell = null;
            binding = false;
            try {
                if (SERVICE.equals(how)) Shizuku.unbindUserService(args(), connection, true);
                else if (s != null) s.destroy();
                else kill(process);
            } catch (RemoteException | RuntimeException ignored) {
                // it ends before it can answer
            }
        });
    }

    String state() {
        if (shell != null) return READY;
        if (!running) return installed() ? STOPPED : MISSING;
        if (Shizuku.isPreV11()) return OLD;
        if (!allowed()) return ASKING;
        return failed ? FAILED : STARTING;
    }

    boolean installed() {
        try {
            context.getPackageManager().getPackageInfo(SHIZUKU, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private static boolean allowed() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Does what's next: opens Shizuku, or has it ask. */
    void fix() {
        String s = state();
        if (ASKING.equals(s)) {
            try {
                Shizuku.requestPermission(ASK);
            } catch (RuntimeException e) {
                Log.w("PaigrCalls", "couldn't ask: " + e);
            }
        } else if (STOPPED.equals(s) || OLD.equals(s)) {
            Intent open = context.getPackageManager().getLaunchIntentForPackage(SHIZUKU);
            if (open != null) context.startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } else if (FAILED.equals(s)) {
            failed = false;
            main.post(this::connect);
        }
        changed.run();
    }

    private static Shizuku.UserServiceArgs args() {
        // A new version of the app is a new helper: the old one would run last version's code.
        return new Shizuku.UserServiceArgs(new ComponentName(BuildConfig.APPLICATION_ID, CallShell.class.getName()))
                .daemon(false).processNameSuffix("calls").debuggable(false).version(BuildConfig.VERSION_CODE);
    }

    private static final String COMMAND = "command", SERVICE = "service";

    private void connect() {
        if (shell == null && !binding && running && !Shizuku.isPreV11() && allowed()) {
            binding = true;
            said = "";
            command();
        }
        changed.run();
    }

    // ------------------------------------------------------------------ the first way: a command

    private void command() {
        int n = ++start;
        how = COMMAND;
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        StringBuilder w = new StringBuilder();
        for (byte x : b) w.append(Character.forDigit(x >> 4 & 15, 16)).append(Character.forDigit(x & 15, 16));
        word = w.toString();
        String run = line(context.getApplicationInfo().sourceDir, context.getPackageName(), android.os.Process.myUid() / 100_000, word);
        new Thread(() -> {
            IRemoteProcess p = null;
            try {
                p = IShizukuService.Stub.asInterface(Shizuku.getBinder()).newProcess(new String[] { "sh", "-c", run }, null, null);
                process = p;
                listen(p, n);   // until it ends
                note(n, "it ended (" + p.exitValue() + ")");
            } catch (RemoteException | IOException | RuntimeException e) {
                note(n, "no command: " + e);
            }
            main.post(() -> tryService(n));
        }, "call-helper").start();
        main.postDelayed(() -> {
            if (n != start || word.isEmpty() || !binding) return;   // it came, or something else did
            note(n, "nothing after " + COMMAND_MS / 1000 + " s");
            kill(process);
            tryService(n);
        }, COMMAND_MS);
    }

    /** What the shell runs: this app's own file, started at ShellMain. */
    static String line(String file, String app, int user, String word) {
        return "exec /system/bin/app_process -Djava.class.path='" + file.replace("'", "'\\''") + "' /system/bin --nice-name=" + app + ":calls "
                + ShellMain.class.getName() + " " + app + ".helper " + user + " " + word + " 2>&1";
    }

    /** Keeps the last of what it prints, which is why it didn't start; a helper that's up prints nothing. */
    private void listen(IRemoteProcess p, int n) throws RemoteException, IOException {
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(p.getInputStream())) {
            byte[] some = new byte[2048];
            for (int got; (got = in.read(some)) > 0; ) note(n, new String(some, 0, got, StandardCharsets.UTF_8).trim());
        }
        p.waitFor();
    }

    private void note(int n, String what) {
        if (n != start || what.isEmpty()) return;
        String all = said.isEmpty() ? what : said + "\n" + what;
        said = all.length() > 1500 ? all.substring(0, 1500) : all;   // the reason is at the top
    }

    private static void kill(IRemoteProcess p) {
        try {
            if (p != null) p.destroy();
        } catch (RemoteException | RuntimeException ignored) {
            // it's gone
        }
    }

    /**
     * The helper is at the door (HelperDoor, on one of Android's threads) and says the word it was given. Gets what it
     * watches, or nothing when it's from a start that was given up.
     */
    IBinder came(String with, IBinder binder) {
        int n = start;
        if (word.isEmpty() || !word.equals(with)) return null;
        word = "";
        main.post(() -> {
            if (n == start) here(binder);
        });
        return life;
    }

    // ------------------------------------------------------------------ the second way: Shizuku's own

    private void tryService(int n) {
        if (n != start || shell != null || !binding) return;
        int mine = ++start;
        word = "";
        how = SERVICE;
        try {
            Shizuku.bindUserService(args(), connection);
            main.postDelayed(() -> {
                if (mine != start || shell != null || !binding) return;
                note(mine, "nothing from a service after " + SERVICE_MS / 1000 + " s");
                fail();
            }, SERVICE_MS);
        } catch (RuntimeException e) {
            note(mine, "no service: " + e);
            fail();
        }
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (!SERVICE.equals(how)) return;
            if (binder == null || !binder.pingBinder()) fail();
            else here(binder);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            // watched already (here)
        }
    };

    // ------------------------------------------------------------------ either way

    private void fail() {
        binding = false;
        failed = true;
        Log.w("PaigrCalls", "no helper: " + said);
        changed.run();
        later(AGAIN_MS);
    }

    /** Starts one later, unless something else did by then. */
    private void later(long ms) {
        int n = start;
        main.postDelayed(() -> {
            if (n == start) connect();
        }, ms);
    }

    private void here(IBinder binder) {
        int n = start;
        cameAt = SystemClock.elapsedRealtime();
        ICallShell s = ICallShell.Stub.asInterface(binder);
        try {
            binder.linkToDeath(() -> main.post(() -> gone(n)), 0);
        } catch (RemoteException e) {
            gone(n);
            return;
        }
        new Thread(() -> {
            String done;
            try {
                done = s.prepare();
            } catch (RemoteException | RuntimeException e) {
                note(n, "it didn't answer: " + e);
                main.post(() -> {
                    if (n == start) fail();
                });
                return;
            }
            main.post(() -> {
                if (n != start) return;
                prepared = done;
                shell = s;
                binding = failed = false;
                changed.run();
            });
        }, "call-helper-prepare").start();
        main.postDelayed(() -> {
            if (n != start || shell != null || !binding) return;
            note(n, "it came, and then did nothing");
            fail();
        }, PREPARE_MS);
    }

    /** The helper ended by itself: another one, as long as Shizuku is there to run it. One that keeps ending gets longer waits. */
    private void gone(int n) {
        if (n != start) return;
        start++;
        shell = null;
        binding = false;
        falls = SystemClock.elapsedRealtime() - cameAt > 60_000 ? 0 : Math.min(falls + 1, 8);
        changed.run();
        later(1_000L << falls);
    }

    // ------------------------------------------------------------------ what it's for

    @Override
    public FileDescriptor open(int way) throws Exception {
        ICallShell s = shell;
        if (s == null) throw new IOException("the helper isn't running");
        ParcelFileDescriptor p = s.open(way);
        if (p == null) throw new IOException("no sound");
        // The descriptor is ours from here on: the wrapper would close it when it's collected.
        FileDescriptor fd = android.system.Os.dup(p.getFileDescriptor());
        p.close();
        return fd;
    }

    @Override
    public void close() {
        ICallShell s = shell;
        if (s == null) return;
        try {
            s.close();
        } catch (RemoteException ignored) {
            // it's gone, and the sound with it
        }
    }

    /** Ends the call this phone is in, whichever app shows it. */
    void hangUp() {
        ICallShell s = shell;
        if (s == null) return;
        try {
            s.hangUp();
        } catch (RemoteException | RuntimeException e) {
            Log.w("PaigrCalls", "the call goes on: " + e);
        }
    }

    /** For the screen that checks calls: what was set up, and how the last call's sound did. */
    String about() {
        ICallShell s = shell;
        try {
            return s == null ? "" : s.about();
        } catch (RemoteException | RuntimeException e) {
            return "";
        }
    }

    String prepared() {
        return prepared;
    }

    /** How the helper was started, and what came of it when it wasn't: for the report. */
    String story() {
        return how + (shell != null || said.isEmpty() ? "" : "\nit said: " + said);
    }
}
