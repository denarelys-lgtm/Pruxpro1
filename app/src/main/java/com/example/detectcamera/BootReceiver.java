package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.UserManager;
import android.util.Log;

import androidx.core.content.ContextCompat;
import com.example.detectcamera.core.PruxCore;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "PruxBoot";
    private static final String ACTION_RESTART = "com.example.detectcamera.RESTART_SERVICE";
    private static final long DEBOUNCE_MS = 60_000L;
    private static final long PENDING_MAX_MS = 9_000L;   // < 10s del BroadcastQueue
    private static final long RECONNECT_MAX_MS = 6_000L;
    private static final long ADB_DELAY_MS = 2_000L;
    private static final long SLEEP_ENTRE_SVCS_MS = 1_500L;

    private static final Set<String> BOOT_ACTIONS = Set.of(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_USER_UNLOCKED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "com.miui.intent.action.BOOT_COMPLETED"
    );

    private static final AtomicLong lastBoot = new AtomicLong(0L);

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        final String action = intent.getAction();
        final boolean isBoot = BOOT_ACTIONS.contains(action);
        final boolean isRestart = ACTION_RESTART.equals(action);
        if (!isBoot && !isRestart) return;

        // Debounce: BOOT_COMPLETED + QUICKBOOT + MIUI llegan juntos
        long now = System.currentTimeMillis();
        if (!isRestart) {
            long last = lastBoot.get();
            if (now - last < DEBOUNCE_MS && !lastBoot.compareAndSet(last, now)) {
                Log.d(TAG, "Boot duplicado ignorado (" + action + ")");
                return;
            }
            lastBoot.set(now);
        }

        Log.i(TAG, "Arranque detectado (" + action + ")");

        PruxCore core = PruxCore.get();
        if (core != null) {
            core.publish("DEVICE_BOOT", "BootReceiver",
                    java.util.Collections.singletonMap("action", action));
        }

        final Context appCtx = context.getApplicationContext();
        final PendingResult pending = goAsync();

        // El PendingResult se cierra UNA sola vez, cuando ya terminamos todo
        // o cuando salta el deadline duro. Nunca antes.
        final AtomicBoolean cerrado = new AtomicBoolean(false);
        final Runnable cerrar = () -> {
            if (cerrado.compareAndSet(false, true)) {
                try { pending.finish(); } catch (Exception ignored) {}
            }
        };
        new Handler(Looper.getMainLooper()).postDelayed(cerrar, PENDING_MAX_MS);

        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            new Thread(() -> {
                try {
                    UserManager um = (UserManager) appCtx.getSystemService(Context.USER_SERVICE);
                    boolean unlocked = Build.VERSION.SDK_INT < 24 || (um != null && um.isUserUnlocked());

                    if (!unlocked) {
                        // Direct Boot: sólo lo crítico. CameraService espera a USER_UNLOCKED.
                        Log.i(TAG, "Direct Boot: arranque diferido de CameraService");
                        tryStartFgs(appCtx, new Intent(appCtx, ServerService.class));
                        scheduleWatchdog(appCtx);
                        cerrar.run();
                        return;
                    }

                    startCoreServices(appCtx);
                    Thread.sleep(SLEEP_ENTRE_SVCS_MS);
                    startAdbAndPrivileges(appCtx, cerrar);

                } catch (Throwable t) {
                    Log.e(TAG, "Error inicializando Prux", t);
                    cerrar.run();
                }
            }, "Prux-Boot").start();
        }, ADB_DELAY_MS);

        scheduleWatchdog(appCtx);
    }

    private void startCoreServices(Context context) {
        tryStartFgs(context, new Intent(context, ServerService.class));
        try {
            tryStartFgs(context, new Intent(context, CameraService.class));
        } catch (Exception e) {
            Log.w(TAG, "CameraService diferido: " + e.getMessage());
        }
    }

    /**
     * Envuelve startForegroundService y, si Android 12+ lo bloquea,
     * cae a AlarmManager para reintentar cuando el sistema lo permita.
     */
    private static void tryStartFgs(Context ctx, Intent svc) {
        try {
            if (Build.VERSION.SDK_INT >= 26) ContextCompat.startForegroundService(ctx, svc);
            else ctx.startService(svc);
        } catch (Throwable t) {
            String name = t.getClass().getSimpleName();
            if (name.contains("ForegroundServiceStartNotAllowed")) {
                String cn = svc.getComponent().getClassName();
                Log.w(TAG, "FGS bloqueado desde boot (" + cn + "). Reintento en 60s.");
                scheduleServiceRetry(ctx, cn);
            } else {
                Log.e(TAG, "Fallo arrancando " + svc.getComponent().getShortClassName(), t);
            }
        }
    }

    private void startAdbAndPrivileges(Context context, Runnable onDone) {
        PruxAdbEngine engine = PruxAdbEngine.get(context);
        engine.startPersistentMonitoring();

        final AtomicBoolean terminado = new AtomicBoolean(false);
        final Runnable finishOnce = () -> {
            if (terminado.compareAndSet(false, true)) onDone.run();
        };

        // Timeout propio: si ADB nunca responde, cerramos de todas formas
        new Handler(Looper.getMainLooper()).postDelayed(finishOnce, RECONNECT_MAX_MS);

        engine.reconnect((success, message) -> {
            try {
                if (success) {
                    Log.i(TAG, "ADB OK. Aplicando privilegios...");
                    PruxPrivilegedBridge.applyBackgroundExemptions(context);
                    PruxPrivilegedBridge.prepareMediaProjection(context);
                    PruxPrivilegedBridge.startProjectionActivity(context);
                } else {
                    Log.w(TAG, "Reconexión ADB fallida: " + message);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Error en privilegios post-ADB", t);
            } finally {
                finishOnce.run();   // ← cerramos SÓLO cuando ADB ya respondió
            }
        });
    }

    private static void scheduleWatchdog(Context ctx) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = buildRestartPi(ctx);
        long when = System.currentTimeMillis() + 15 * 60 * 1000L;
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
        }
    }

    private static void scheduleServiceRetry(Context ctx, String className) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        Intent i = new Intent(ctx, BootReceiver.class)
                .setAction(ACTION_RESTART)
                .putExtra("retry_class", className);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getBroadcast(ctx, className.hashCode(), i, flags);
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 60_000L, pi);
    }

    private static PendingIntent buildRestartPi(Context ctx) {
        Intent i = new Intent(ctx, BootReceiver.class).setAction(ACTION_RESTART);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(ctx, 0xB007, i, flags);
    }
}
