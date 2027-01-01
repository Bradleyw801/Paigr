package com.textrelay.texts;

import android.Manifest;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * Keeps a call going while its screen isn't on top: Android lets an app in the background use the microphone only from
 * a service like this, started while the person was looking (they had just answered, or called).
 */
public final class CallService extends Service {
    private static volatile CallService running;

    static void start(Context context) {
        try {
            context.startForegroundService(new Intent(context, CallService.class));
        } catch (RuntimeException e) {
            // Not from the background: the call goes on as long as its screen, or the phone's own, is there.
            Log.w("PaigrCalls", "no service for the call: " + e);
        }
    }

    /** One that was asked for and hasn't started yet finds no call when it does, and ends by itself. */
    static void stop() {
        CallService s = running;
        if (s == null) return;
        running = null;
        s.stopForeground(STOP_FOREGROUND_REMOVE);
        s.stopSelf();
    }

    static boolean running() {
        return running != null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Calls calls = Calls.get(this);
        Handset.State s = calls.state();
        Notification n = calls.notes.ongoing(s);
        int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL;
        if (Build.VERSION.SDK_INT >= 30 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        try {
            startForeground(CallNotes.ONGOING_ID, n, type);
        } catch (RuntimeException e) {
            Log.w("PaigrCalls", "without the microphone: " + e);
            try {
                startForeground(CallNotes.ONGOING_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL);
            } catch (RuntimeException x) {
                Log.w("PaigrCalls", "no service for the call: " + x);
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        running = this;
        if (!calls.state().inCall()) stop();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
