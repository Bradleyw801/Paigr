package com.textrelay.texts;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/** Starts before anything else in the app: how it connects (Tor or not) is known before its first request. */
public class App extends Application {
    /** This app's screens on show now. */
    private static volatile int showing;

    @Override
    public void onCreate() {
        super.onCreate();
        Tor.init(this);
        registerActivityLifecycleCallbacks(new ActivityLifecycleCallbacks() {
            @Override
            public void onActivityStarted(Activity a) {
                showing++;
            }

            @Override
            public void onActivityStopped(Activity a) {
                showing = Math.max(0, showing - 1);
            }

            @Override
            public void onActivityCreated(Activity a, Bundle b) {
            }

            @Override
            public void onActivityResumed(Activity a) {
            }

            @Override
            public void onActivityPaused(Activity a) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity a, Bundle b) {
            }

            @Override
            public void onActivityDestroyed(Activity a) {
            }
        });
    }

    /** Whether the person is looking at this app. */
    static boolean visible() {
        return showing > 0;
    }
}
