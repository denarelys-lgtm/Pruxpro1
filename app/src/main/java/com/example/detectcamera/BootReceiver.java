package com.example.detectcamera;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.example.detectcamera.core.PruxCore;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "DetectCameraBoot";

    // CORREGIDO: Set.of() es Java 9 / API 30+. HashSet para minSdk 26.
    private static final Set<String> BOOT_ACTIONS = new HashSet<>(Arrays.asList(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
            "com.miui.intent.action.BOOT_COMPLETED"
    ));

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        final String action = intent.getAction();

        boolean isBootAction = BOOT_ACTIONS.contains(action);
        boolean isRestartAction = action.equals("com.example.detectcamera.RESTART_SERVICE")
                || (intent.getComponent() != null
                    && "ServerService".equals(intent.getComponent().getClassName()));

        if (!isBootAction && !isRestartAction) {
            Log.d(TAG, "Acción ignorada: " + action);
            return;
        }

        Log.i(TAG, "Evento de inicio detectado (" + action + ")");

        try {
            PruxCore core = PruxCore.get();
            if (core != null) {
                core.publish("DEVICE_BOOT", "BootReceiver",
                        Collections.singletonMap("action", action));
            }
        } catch (Throwable e) {
            Log.e(TAG, "Error al publicar DEVICE_BOOT", e);
        }

        final Context appContext = context.getApplicationContext();
        final PendingResult pending = goAsync();

        Handler handler = new Handler(Looper.getMainLooper());

        handler.postDelayed(() -> new Thread("Prux-Boot-Stable") {
            @Override
            public void run() {
                try {
                    startCoreServices(appContext);

                    long sleepTime = Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                            ? 2500L : 1500L;
                    Thread.sleep(sleepTime);

                    startAdbAndPrivileges(appContext, pending);
                    Log.i(TAG, "Servicios críticos de Prux estabilizados tras boot.");
                } catch (Throwable t) {
                    Log.e(TAG, "Error post-boot: ", t);
                    if (pending != null) {
                        try { pending.finish(); } catch (Throwable ignored) {}
                    }
                }
            }
        }.start(), 2500L);

        handler.postDelayed(
                () -> new Thread("Prux-Second-Safety").start(),
                4500L);
    }

    private void startCoreServices(Context context) {
        try {
            ContextCompat.startForegroundService(
                    context,
                    new Intent(context, ServerService.class));

            ContextCompat.startForegroundService(
                    context,
                    new Intent(context, CameraService.class));

        } catch (Throwable e) {
            Log.e(TAG, "Error al iniciar servicios principales", e);
            try { Thread.sleep(1000L); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            try {
                ContextCompat.startForegroundService(
                        context,
                        new Intent(context, ServerService.class));
            } catch (Throwable ignored) {}
        }
    }

    private void startAdbAndPrivileges(Context context, PendingResult pending) {
        PruxAdbEngine engine = null;
        for (int i = 0; i < 2 && engine == null; i++) {
            try {
                Thread.sleep(500L);
                engine = PruxAdbEngine.get(context);
            } catch (Throwable ignored) {}
        }
        if (engine == null) {
            if (pending != null) {
                try { pending.finish(); } catch (Throwable ignored) {}
            }
            return;
        }

        try { engine.startPersistentMonitoring(); } catch (Throwable ignored) {}

        engine.reconnect((success, message) -> {
            try {
                if (!success) {
                    Log.e(TAG, "Reconexión ADB fallida: " + message);
                    return;
                }
                Log.i(TAG, "ADB estable tras boot. Aplicando privilegios...");
                try { PruxPrivilegedBridge.applyBackgroundExemptions(context); }
                catch (Throwable ignored) {}
                try { PruxPrivilegedBridge.prepareMediaProjection(context); }
                catch (Throwable ignored) {}
            } catch (Throwable t) {
                Log.e(TAG, "Error al aplicar privilegios tras ADB", t);
            } finally {
                if (pending != null) {
                    try { pending.finish(); } catch (Throwable ignored) {}
                }
            }
        });
    }
}
