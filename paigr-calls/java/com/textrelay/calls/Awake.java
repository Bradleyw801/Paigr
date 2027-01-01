package com.textrelay.calls;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

/** Keeps a phone working through a call with its screen off: the processor, and Wi-Fi at its full pace. */
public final class Awake {
    private final Context context;
    private PowerManager.WakeLock processor;
    private WifiManager.WifiLock wifi;
    private boolean made;

    public Awake(Context context) {
        this.context = context;
    }

    public synchronized void on(boolean on) {
        try {
            if (!made && on) make();
            if (processor != null && on != processor.isHeld()) {
                if (on) processor.acquire(6 * 3600_000L);
                else processor.release();
            }
            if (wifi != null && on != wifi.isHeld()) {
                if (on) wifi.acquire();
                else wifi.release();
            }
        } catch (RuntimeException e) {
            Log.w("PaigrCalls", "no lock: " + e);
        }
    }

    @SuppressWarnings("deprecation")   // the newer kind works only while the screen is on; the older one does nothing from Android 14
    private void make() {
        made = true;
        PowerManager pm = context.getSystemService(PowerManager.class);
        if (pm != null) {
            processor = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "paigr:call");
            processor.setReferenceCounted(false);
        }
        try {
            WifiManager wm = context.getSystemService(WifiManager.class);
            if (wm == null) return;
            wifi = wm.createWifiLock(Build.VERSION.SDK_INT >= 34 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "paigr:call");
            wifi.setReferenceCounted(false);
        } catch (RuntimeException | LinkageError e) {
            Log.w("PaigrCalls", "no Wi-Fi lock: " + e);
        }
    }
}
