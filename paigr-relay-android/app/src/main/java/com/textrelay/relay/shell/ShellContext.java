/*
 * The way a process started from Android's shell gets to use the audio system is scrcpy's
 * (https://github.com/Genymobile/scrcpy, FakeContext and Workarounds, Copyright (C) 2018 Genymobile and
 * Copyright (C) 2018-2026 Romain Vimont, Apache License 2.0), cut down to what this needs and changed to fit.
 */
package com.textrelay.relay.shell;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Who the helper is, as Android's audio service sees it: the shell's own package. Sound opened under any other name
 * is refused, or worse, opens and stays silent.
 */
@SuppressLint({ "PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi" })
final class ShellContext extends ContextWrapper {
    static final String PACKAGE = "com.android.shell";

    private ShellContext(Context base) {
        super(base);
    }

    /** Makes the whole process the shell's, once: some of Android's audio classes ask the process, not a context. */
    static ShellContext install() {
        Context system = null;
        Object thread = null;
        try {
            Class<?> type = Class.forName("android.app.ActivityThread");
            thread = type.getMethod("currentActivityThread").invoke(null);
            Method get = type.getDeclaredMethod("getSystemContext");
            get.setAccessible(true);
            system = (Context) get.invoke(thread);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(CallShell.TAG, "no system context: " + e);
        }
        ShellContext context = new ShellContext(system);
        try {
            Application app = Instrumentation.newApplication(Application.class, context);
            Field f = Class.forName("android.app.ActivityThread").getDeclaredField("mInitialApplication");
            f.setAccessible(true);
            f.set(thread, app);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(CallShell.TAG, "the process keeps its own name: " + e);
        }
        return context;
    }

    @Override
    public String getPackageName() {
        return PACKAGE;
    }

    @Override
    public String getOpPackageName() {
        return PACKAGE;
    }

    @TargetApi(31)
    @Override
    public AttributionSource getAttributionSource() {
        return new AttributionSource.Builder(Process.SHELL_UID).setPackageName(PACKAGE).build();
    }

    // From Android 14 on; not in every SDK this compiles against.
    @SuppressWarnings("unused")
    public int getDeviceId() {
        return 0;
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    @Override
    public Context createPackageContext(String packageName, int flags) {
        return this;
    }
}
