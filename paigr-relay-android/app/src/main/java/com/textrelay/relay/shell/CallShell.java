package com.textrelay.relay.shell;

import android.content.Context;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import com.textrelay.relay.BuildConfig;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Paigr Relay's helper, run by Shizuku as Android's shell user in a process of its own (ICallShell says what for,
 * ShellMain how it starts). It ends when Paigr Relay does.
 */
public final class CallShell extends ICallShell.Stub {
    static final String TAG = "PaigrCallShell";
    private static final int SHELL = 2000;

    private final ShellContext context;
    private CallTap tap;
    private String last = "";

    /** Made by ShellMain, or by Shizuku when it starts the helper its own way. */
    public CallShell(Context app) {
        if (Os.getuid() == 0) {
            // Shizuku started with root: the audio service knows the shell user, and no app by root's number.
            try {
                Os.setgid(SHELL);
                Os.setuid(SHELL);
            } catch (ErrnoException e) {
                Log.w(TAG, "still root: " + e.getMessage());
            }
        }
        context = ShellContext.install();
    }

    @Override
    public void destroy() {
        close();
        System.exit(0);
    }

    @Override
    public String prepare() {
        String app = BuildConfig.APPLICATION_ID;
        StringBuilder said = new StringBuilder();
        // Following calls beside the phone's own Phone app is a setting only the shell can turn on for an app.
        said.append(run("cmd", "appops", "set", app, "MANAGE_ONGOING_CALLS", "allow"));
        for (String p : new String[] { "READ_PHONE_STATE", "CALL_PHONE" }) {
            said.append(run("pm", "grant", app, "android.permission." + p));
        }
        said.append(run("cmd", "deviceidle", "whitelist", "+" + app));
        return said.toString();
    }

    private static String run(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            byte[] out = new byte[600];
            int n = Math.max(0, p.getInputStream().read(out));
            if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroy();
            String said = new String(out, 0, n).trim().replaceAll("\\s+", " ");
            return String.join(" ", command) + (said.isEmpty() ? ": ok\n" : ": " + said + "\n");
        } catch (IOException e) {
            return String.join(" ", command) + ": " + e.getMessage() + "\n";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    @Override
    public synchronized ParcelFileDescriptor open(int way) throws RemoteException {
        close();
        try {
            tap = CallTap.open(context, way);
            return tap.start();
        } catch (IOException | RuntimeException e) {
            tap = null;
            last = e.getMessage();
            Log.w(TAG, "no sound: " + last);
            throw new IllegalStateException(last);   // one of the few kinds that reach the app with their words
        }
    }

    @Override
    public synchronized void close() {
        if (tap != null) {
            tap.close("closed");
            last = tap.about();
        }
        tap = null;
    }

    @Override
    public void hangUp() {
        try {
            IBinder telecom = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "telecom");
            Object service = Class.forName("com.android.internal.telecom.ITelecomService$Stub").getMethod("asInterface", IBinder.class).invoke(null, telecom);
            if (Boolean.TRUE.equals(service.getClass().getMethod("endCall", String.class).invoke(service, ShellContext.PACKAGE))) return;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Android's own way to hang up didn't work: " + e);
        }
        run("input", "keyevent", "KEYCODE_ENDCALL");
    }

    @Override
    public synchronized String about() {
        return "android=" + Build.VERSION.SDK_INT + " uid=" + Os.getuid() + " " + (tap != null ? tap.about() : last);
    }
}
