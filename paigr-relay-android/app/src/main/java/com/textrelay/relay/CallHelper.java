package com.textrelay.relay;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;

import com.textrelay.relay.shell.CallShell;
import com.textrelay.relay.shell.ICallShell;

import java.io.FileDescriptor;
import java.io.IOException;

import rikka.shizuku.Shizuku;

/**
 * This app's end of its helper (CallShell): finds Shizuku, asks it once for your permission, and has it run the helper.
 * Everything Shizuku says arrives on the main thread.
 */
final class CallHelper implements CallSound.Helper {
    static final String SHIZUKU = "moe.shizuku.privileged.api";
    private static final int ASK = 71;

    /** Why there's no helper, as the screen and the devices tell it. */
    static final String MISSING = "shizuku_missing", STOPPED = "shizuku_stopped", ASKING = "shizuku_ask", OLD = "shizuku_old",
            STARTING = "starting", FAILED = "helper_failed", READY = "ready";

    private final Context context;
    private final Runnable changed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile ICallShell shell;
    private volatile String prepared = "";
    private volatile boolean running, binding, failed;
    private boolean watching;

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
                shell = null;
                running = binding = false;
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
            if (shell == null && !binding) return;
            try {
                Shizuku.unbindUserService(args(), connection, true);
            } catch (RuntimeException ignored) {
                // Shizuku stopped first, and took the helper along
            }
            shell = null;
            binding = false;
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

    private void connect() {
        if (shell == null && !binding && running && !Shizuku.isPreV11() && allowed()) {
            binding = true;
            try {
                Shizuku.bindUserService(args(), connection);
                main.postDelayed(() -> {
                    if (shell != null || !binding) return;
                    binding = false;   // it never came up
                    failed = true;
                    changed.run();
                }, 20_000);
            } catch (RuntimeException e) {
                binding = false;
                failed = true;
                Log.w("PaigrCalls", "no helper: " + e);
            }
        }
        changed.run();
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            if (binder == null || !binder.pingBinder()) {
                failed = true;
                changed.run();
                return;
            }
            ICallShell s = ICallShell.Stub.asInterface(binder);
            new Thread(() -> {
                try {
                    prepared = s.prepare();
                    shell = s;
                    failed = false;
                } catch (RemoteException | RuntimeException e) {
                    failed = true;
                    Log.w("PaigrCalls", "the helper didn't answer: " + e);
                }
                main.post(changed);
            }, "call-helper").start();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            shell = null;
            binding = false;
            changed.run();
            main.postDelayed(CallHelper.this::connect, 2_000);
        }
    };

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
}
