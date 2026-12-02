
package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public class WatchdogAlarmReceiver extends BroadcastReceiver {

    private static final long INTERVALO_MS = 15 * 60 * 1000L; // 15 min (mínimo Doze)
    private static final int REQ = 0xB0B;

    @Override public void onReceive(Context ctx, Intent intent) {
        if (AudioForegroundService.isRunning()) {
            // Sigue vivo: sólo reprograma
            schedule(ctx);
            return;
        }
        // Se murió pese al FGS: relanzar en modo recordado
        int modo = PruxPrefs.getAudioMode();
        if (modo != 0) {
            AudioForegroundService.start(ctx, modo, null);
            schedule(ctx);
        }
    }

    public static void schedule(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = pending(ctx);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + INTERVALO_MS, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + INTERVALO_MS, pi);
            }
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + INTERVALO_MS, pi);
        }
    }

    public static void scheduleImmediate(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 5_000L, pending(ctx));
    }

    public static void cancel(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        am.cancel(pending(ctx));
    }

    private static PendingIntent pending(Context ctx) {
        Intent i = new Intent(ctx, WatchdogAlarmReceiver.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, REQ, i, flags);
    }
}
