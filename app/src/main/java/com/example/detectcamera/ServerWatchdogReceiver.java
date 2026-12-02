package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

public class ServerWatchdogReceiver extends BroadcastReceiver {
    private static final String TAG = "ServerWatchdog";
    private static final long INTERVALO_MS = 15 * 60 * 1000L;
    private static final int REQ = 0xB007;

    @Override public void onReceive(Context ctx, Intent intent) {
        if (ServerService.isAlive()) {
            Log.d(TAG, "ServerService vivo, reprogramando");
            schedule(ctx);
            return;
        }
        Log.w(TAG, "ServerService muerto → relanzando");
        try {
            Intent svc = new Intent(ctx, ServerService.class)
                    .setAction("WATCHDOG_RESTART");
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(svc);
            } else {
                ctx.startService(svc);
            }
        } catch (Throwable t) {
            Log.e(TAG, "No se pudo relanzar FGS desde watchdog", t);
            // Reprogramar de todas formas para no perder la cadena
        }
        schedule(ctx);
    }

    public static void schedule(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        Intent i = new Intent(ctx, ServerWatchdogReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, REQ, i, flags);
        long when = System.currentTimeMillis() + INTERVALO_MS;
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
        }
    }
}
