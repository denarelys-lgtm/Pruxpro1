package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.IOException;

import com.example.detectcamera.core.PruxCore;
import com.example.detectcamera.core.PruxPrefs;

/**
 * Servicio persistente del servidor Android.
 * El servidor y el monitor ADB son independientes.
 */
public class ServerService extends Service {

    private static final String TAG = "ServerService";
    private static final String CHANNEL_ID = "ServerServiceChannel";
    private static final int NOTIFICATION_ID = 7001;

    private volatile boolean running;
    private volatile boolean serviceActive;
    private final Handler persistenceHandler = new Handler(Looper.getMainLooper());
    private static final long PERSISTENCE_CHECK_MS = 45_000L;
    private long lastCameraRecoveryAttempt;

    private final Runnable persistenceCheck = new Runnable() {
        @Override public void run() {
            if (!serviceActive) return;
            verifyAndRecoverComponents();
            persistenceHandler.postDelayed(this, PERSISTENCE_CHECK_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        serviceActive = true;
        PruxPrefs.init(this);

        createNotificationChannel();
        reportCoreState("network", "STARTING", "SERVER_STARTING");
        registerNetworkRecovery();
        registerCameraRecovery();
        registerAudioRecovery();

        startForeground(NOTIFICATION_ID, buildNotification("Inicializando servidor..."));
        persistenceHandler.removeCallbacks(persistenceCheck);
        persistenceHandler.postDelayed(persistenceCheck, PERSISTENCE_CHECK_MS);

        try {
            WebServerManager.start(this);
            running = true;
            reportCoreState("network", "RUNNING", "SERVER_STARTED");
            updateNotification();
            Log.i(TAG, "Servidor Android iniciado y escuchando en puerto "
                    + WebServerManager.getPuerto());

            DeviceRegistryManager.registrarDispositivoEnNube(getApplicationContext(), null);
            CloudflareTunnelManager.iniciarTunel(this);
        } catch (IOException e) {
            running = false;
            reportCoreState("network", "ERROR", "SERVER_START_FAILED");
            Log.e(TAG, "No se pudo iniciar WebServer; Cloudflare no será iniciado", e);
        }

        PruxAdbEngine.get(this).startPersistentMonitoring();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    private void verifyAndRecoverComponents() {
        if (!serviceActive) return;

        // ── Servidor HTTP ──
        try {
            if (!WebServerManager.isRunning()) {
                Log.w(TAG, "Watchdog: WebServer detenido; intentando recuperarlo.");
                WebServerManager.start(getApplicationContext());
                running = true;
                updateNotification();
            }
        } catch (Throwable error) {
            running = false;
            Log.e(TAG, "Watchdog: recuperación del servidor falló", error);
        }

        // ── Túnel Cloudflare ──
        try {
            if (running && !CloudflareTunnelManager.isRequested()) {
                Log.w(TAG, "Watchdog: recuperando solicitud del túnel Cloudflare.");
                CloudflareTunnelManager.iniciarTunel(getApplicationContext());
            }
        } catch (Throwable error) {
            Log.e(TAG, "Watchdog: recuperación Cloudflare falló", error);
        }

        // ── ADB ──
        try {
            PruxAdbEngine.get(getApplicationContext()).startPersistentMonitoring();
        } catch (Throwable error) {
            Log.w(TAG, "Watchdog: monitor ADB no disponible", error);
        }

        // ── Cámara ──
        try {
            if (PruxPrefs.isCameraOn()) {
                CameraService svc = CameraService.getInstance();
                if (svc == null) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastCameraRecoveryAttempt >= 60_000L) {
                        lastCameraRecoveryAttempt = now;
                        Log.w(TAG, "Watchdog: CameraService ausente; solicitando recuperación.");
                        try {
                            ContextCompat.startForegroundService(getApplicationContext(),
                                    new Intent(getApplicationContext(), CameraService.class));
                        } catch (Throwable t) {
                            Log.w(TAG, "Watchdog: Android no permitió reactivar CameraService en segundo plano", t);
                        }
                    }
                } else {
                    svc.asegurarCamaraActiva();
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Watchdog: cámara", error);
        }

        // ── Audio ──
        try {
            int modo = PruxPrefs.getAudioMode();
            if (modo != 0) {
                WebServer ws = WebServerManager.get();
                if (ws != null && !ws.isAudioActivo()) {
                    Log.w(TAG, "Watchdog: audio caído (modo=" + modo + "); rearmando.");
                    ws.rearmarAudio(modo);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Watchdog: audio", error);
        }
    }

    private Notification buildNotification(String text) {
        String ip = "Servidor local";
        if (WebServerManager.get() != null) {
            int puerto = WebServerManager.getPuerto();
            ip = "Servidor activo en :" + puerto;
        }

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("DetectCamera")
                .setContentText(text + " · " + ip)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification("Servidor activo"));
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID,
                        "Servidor DetectCamera",
                        NotificationManager.IMPORTANCE_MIN));
            }
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        serviceActive = false;
        persistenceHandler.removeCallbacks(persistenceCheck);
        reportCoreState("network", "STOPPED", "SERVER_DESTROYED");
        PruxCore core = PruxCore.get();
        if (core != null) {
            core.recovery().unregister("network");
            core.recovery().unregister("camera");
            core.recovery().unregister("audio");
        }

        WebServerManager.stop();
        CloudflareTunnelManager.detenerTunel();

        Log.w(TAG, "ServerService destruido");
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            Context app = getApplicationContext();
            Intent restartIntent = new Intent(app, ServerService.class);
            PendingIntent restart = PendingIntent.getService(app, 701, restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager alarms = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (alarms != null) {
                long trigger = SystemClock.elapsedRealtime() + 5_000L;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, restart);
                } else {
                    alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, trigger, restart);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "No se pudo programar el respaldo tras quitar Recientes", error);
        }
        super.onTaskRemoved(rootIntent);
    }

    private void registerNetworkRecovery() {
        PruxCore core = PruxCore.get();
        if (core == null) return;
        core.recovery().register("network", () -> {
            if (!serviceActive) return false;
            try {
                WebServerManager.stop();
                WebServerManager.start(getApplicationContext());
                running = true;
                updateNotification();
                CloudflareTunnelManager.iniciarTunel(getApplicationContext());
                Log.i(TAG, "Servidor recuperado por PRUX CORE");
                return true;
            } catch (IOException error) {
                Log.e(TAG, "Reintento de recuperación del servidor falló", error);
                return false;
            }
        });
    }

    private void registerCameraRecovery() {
        PruxCore core = PruxCore.get();
        if (core == null) return;
        core.recovery().register("camera", () -> {
            if (!serviceActive) return false;
            if (!PruxPrefs.isCameraOn()) return true;
            CameraService svc = CameraService.getInstance();
            if (svc == null) {
                try {
                    ContextCompat.startForegroundService(getApplicationContext(),
                            new Intent(getApplicationContext(), CameraService.class));
                    return true;
                } catch (Throwable t) {
                    Log.w(TAG, "Android rechazó reactivar CameraService", t);
                    return false;
                }
            }
            svc.iniciarCamara();
            return svc.asegurarCamaraActivaWrapper();
        });
    }

    private void registerAudioRecovery() {
        PruxCore core = PruxCore.get();
        if (core == null) return;
        core.recovery().register("audio", () -> {
            if (!serviceActive) return false;
            int modo = PruxPrefs.getAudioMode();
            if (modo == 0) return true;
            WebServer ws = WebServerManager.get();
            if (ws == null) return false;
            ws.rearmarAudio(modo);
            return ws.isAudioActivo();
        });
    }

    private void reportCoreState(String key, String state, String event) {
        PruxCore core = PruxCore.get();
        if (core != null) core.reportComponent(key, state, event, null);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
