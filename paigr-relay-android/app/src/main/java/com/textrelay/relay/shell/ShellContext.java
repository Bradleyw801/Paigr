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
import android.content.pm.ApplicationInfo;
import android.os.Process;
import android.util.Log;

import java.lang.reflect.Constructor;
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
            if (thread == null) thread = thread(type);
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

    /** A process started as a command has none of what Android's classes take for granted in an app: this much is enough. */
    private static Object thread(Class<?> type) throws ReflectiveOperationException {
        Object thread = make(type);
        set(type, null, "sCurrentActivityThread", thread);
        set(type, thread, "mSystemThread", true);
        try {
            Class<?> configurations = Class.forName("android.app.ConfigurationController");
            Constructor<?> c = configurations.getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"));
            c.setAccessible(true);
            set(type, thread, "mConfigurationController", c.newInstance(thread));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(CallShell.TAG, "no configuration: " + e);   // only some phones ask for it
        }
        try {
            ApplicationInfo shell = new ApplicationInfo();
            shell.packageName = shell.processName = PACKAGE;
            shell.uid = Process.SHELL_UID;
            Class<?> binding = Class.forName("android.app.ActivityThread$AppBindData");
            Object bound = make(binding);
            set(binding, bound, "appInfo", shell);
            set(binding, bound, "processName", PACKAGE);
            set(type, thread, "mBoundApplication", bound);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(CallShell.TAG, "the process has no name: " + e);
        }
        return thread;
    }

    private static Object make(Class<?> type) throws ReflectiveOperationException {
        Constructor<?> c = type.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }

    private static void set(Class<?> type, Object on, String field, Object value) throws ReflectiveOperationException {
        Field f = type.getDeclaredField(field);
        f.setAccessible(true);
        f.set(on, value);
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
