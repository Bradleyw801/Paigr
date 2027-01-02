package com.textrelay.relay.shell;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.system.Os;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Where the helper (CallShell) starts. Shizuku runs it as a plain command, as Android's shell user:
 *   app_process -Djava.class.path=(this app) /system/bin com.textrelay.relay.shell.ShellMain (door) (user) (word)
 * Shizuku has a way of its own to start helpers, its "user services", but that one fails on phones by several makers
 * (RikkaApps/Shizuku issues 1198 and 2800), so it's only the second choice (CallHelper).
 *
 * What it prints goes into the report on Paigr Relay's Calls screen, and is all anyone sees when it doesn't start.
 */
public final class ShellMain {
    /** What's asked of the door (HelperDoor), and the two things handed over there. */
    public static final String HELPER = "helper", APP = "app";

    private ShellMain() {
    }

    public static void main(String[] args) {
        try {
            Thread.setDefaultUncaughtExceptionHandler((t, e) -> fail(e));
            if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
            CallShell shell = new CallShell(null);
            IBinder app = handOver(args[0], Integer.parseInt(args[1]), args[2], shell.asBinder());
            if (app == null) {
                System.out.println("nobody was waiting for it");
                System.exit(3);
                return;
            }
            app.linkToDeath(() -> System.exit(0), 0);
            Looper.loop();
        } catch (Throwable e) {
            fail(e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e);
        }
    }

    private static void fail(Throwable e) {
        e.printStackTrace(System.out);
        System.out.flush();
        System.exit(1);
    }

    /**
     * Gives the helper to Paigr Relay, and gets something of Paigr Relay's to watch. The door is a content provider,
     * reached the way Android's own "content" command reaches one, since a process like this has no app to do it with.
     */
    private static IBinder handOver(String door, int user, String word, IBinder helper) throws ReflectiveOperationException {
        Object activities = ActivityManager.class.getMethod("getService").invoke(null);
        Class<?> service = Class.forName("android.app.IActivityManager");
        IBinder token = new Binder();
        Object holder = service.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(activities, door, user, token, "paigr");
        if (holder == null) throw new IllegalStateException("no door at " + door);
        try {
            Object provider = holder.getClass().getField("provider").get(holder);
            Bundle given = new Bundle();
            given.putBinder(HELPER, helper);
            AttributionSource me = new AttributionSource.Builder(Os.getuid()).setPackageName(ShellContext.PACKAGE).build();
            Method call = Class.forName("android.content.IContentProvider")
                    .getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class);
            Bundle got = (Bundle) call.invoke(provider, me, door, HELPER, word, given);
            return got == null ? null : got.getBinder(APP);
        } finally {
            try {
                service.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class).invoke(activities, door, token, user);
            } catch (ReflectiveOperationException ignored) {
                // it's let go when this process ends
            }
        }
    }
}
