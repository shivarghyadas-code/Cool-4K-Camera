package com.shivarghya.cool4k;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

/**
 * Watches how hot the phone is, using three signals:
 * 1. battery temperature (the number the phone's own overheating warning is based on),
 * 2. Android's thermal status (NONE .. SHUTDOWN), which ColorOS reports when it starts throttling,
 * 3. thermal headroom: Android's forecast of how close the phone will be to throttling in 10 s.
 */
final class HeatGuard {

    interface Listener {
        void onHeatChanged();
    }

    float batteryC = Float.NaN;
    boolean charging;
    int status = PowerManager.THERMAL_STATUS_NONE;
    float headroom = Float.NaN;

    private final Context ctx;
    private final Listener listener;
    private final PowerManager pm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean running;

    private final BroadcastReceiver battery = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int t = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (t != Integer.MIN_VALUE) batteryC = t / 10f;
            charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            listener.onHeatChanged();
        }
    };

    private final PowerManager.OnThermalStatusChangedListener thermal;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (Build.VERSION.SDK_INT >= 30) {
                try {
                    float h = pm.getThermalHeadroom(10);
                    if (!Float.isNaN(h)) headroom = h;
                } catch (Exception ignored) {
                }
            }
            listener.onHeatChanged();
            main.postDelayed(this, 10_000);
        }
    };

    HeatGuard(Context c, Listener l) {
        ctx = c;
        listener = l;
        pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        thermal = s -> {
            status = s;
            listener.onHeatChanged();
        };
    }

    void start() {
        if (running) return;
        running = true;
        Intent sticky = ctx.registerReceiver(battery, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (sticky != null) battery.onReceive(ctx, sticky);
        try {
            status = pm.getCurrentThermalStatus();
            pm.addThermalStatusListener(ctx.getMainExecutor(), thermal);
        } catch (Exception ignored) {
        }
        main.post(poll);
    }

    void stop() {
        if (!running) return;
        running = false;
        try {
            ctx.unregisterReceiver(battery);
        } catch (Exception ignored) {
        }
        try {
            pm.removeThermalStatusListener(thermal);
        } catch (Exception ignored) {
        }
        main.removeCallbacks(poll);
    }

    /**
     * 0 = cool, 1 = warm, 2 = hot, 3 = too hot.
     * With the default limit of 46 C: warm from 40 C, hot from 43 C, too hot at 46 C.
     */
    int level(int stopTemp) {
        int l = 0;
        if (!Float.isNaN(batteryC)) {
            if (batteryC >= stopTemp) l = 3;
            else if (batteryC >= stopTemp - 3) l = 2;
            else if (batteryC >= stopTemp - 6) l = 1;
        }
        if (status >= PowerManager.THERMAL_STATUS_SEVERE) l = 3;
        else if (status >= PowerManager.THERMAL_STATUS_MODERATE) l = Math.max(l, 2);
        else if (status >= PowerManager.THERMAL_STATUS_LIGHT) l = Math.max(l, 1);
        if (!Float.isNaN(headroom)) {
            if (headroom >= 0.95f) l = Math.max(l, 2);
            else if (headroom >= 0.80f) l = Math.max(l, 1);
        }
        return l;
    }
}
