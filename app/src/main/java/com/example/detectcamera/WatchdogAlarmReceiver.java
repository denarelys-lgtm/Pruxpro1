package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import com.example.detectcamera.core.PruxPrefs;

public class WatchdogAlarmReceiver extends BroadcastReceiver {

    private static final String TAG = "WatchdogAlarm";
    private static final long INTERVALO_MS = 15 * 60 * 1000L;
    private static final int REQ = 0xB0B;

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (AudioForegroundService.isRunning()) {
            schedule(ctx);
            return;
        }

        int modo = 0;
        try {
            modo = PruxPrefs.getAudioMode();
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo leer modo de audio", t);
        }

        if (modo != 0) {
            Log.w(TAG, "Audio muerto (modo=" + modo + "), relanzando");
            try {
                AudioForegroundService.start(ctx, modo, null);
            } catch (Throwable t) {
                Log.e(TAG, "No se pudo relanzar AudioForegroundService", t);
            }
            schedule(ctx);
        }
    }

    public static void schedule(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            PendingIntent pi = pending(ctx);
            long when = System.currentTimeMillis() + INTERVALO_MS;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
                } else {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
                }
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "schedule falló", t);
        }
    }

    public static void scheduleImmediate(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            am.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 5000L,
                    pending(ctx));
        } catch (Throwable t) {
            Log.w(TAG, "scheduleImmediate falló", t);
        }
    }

    public static void cancel(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            am.cancel(pending(ctx));
        } catch (Throwable ignored) {}
    }

    private static PendingIntent pending(Context ctx) {
        Intent i = new Intent(ctx, WatchdogAlarmReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(ctx, REQ, i, flags);
    }
}
