package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.detectcamera.core.PruxCore;
import com.example.detectcamera.core.PruxPrefs;

public class ServerService extends Service {

    private static final String TAG = "ServerService";
    private static final String CHANNEL_ID = "ServerServiceChannel";
    private static final int NOTIFICATION_ID = 7001;
    private static final String ACTION_RESTART = "RESTART_AFTER_TASK_REMOVED";

    private static final long PERSISTENCE_CHECK_MS = 45_000L;
    private static final long EXTERNAL_WATCHDOG_MS = 15 * 60 * 1000L;
    private static final long AUDIO_REARM_SETTLE_MS = 400L;
    private static final long CAMERA_RECOVERY_COOLDOWN_MS = 60_000L;

    private volatile boolean running;
    private volatile boolean serviceActive;
    private long lastCameraRecoveryAttempt;

    private final ScheduledExecutorService recoveryExec =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "ServerRecovery");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
    private volatile ScheduledFuture<?> persistenceFuture;
    private PowerManager.WakeLock cpuLock;

    // ───────────────────────── onCreate ─────────────────────────

    @Override
    public void onCreate() {
        super.onCreate();
        serviceActive = true;

        // 1) FGS lo antes posible: canal + notificación ANTES de cualquier I/O
        createNotificationChannel();
        startForegroundCompat("Inicializando servidor...");

        // 2) Prefs con red de seguridad (nunca bloquea el arranque del FGS)
        try {
            PruxPrefs.init(this);
        } catch (Throwable t) {
            Log.e(TAG, "PruxPrefs.init falló; arrancando con defaults", t);
        }

        reportCoreState("network", "STARTING", "SERVER_STARTING");
        registerRecoveries();

        // 3) Servidor HTTP — try/catch independiente del Cloudflare
        boolean serverOk = false;
        try {
            WebServerManager.start(this);
            serverOk = true;
            running = true;
            reportCoreState("network", "RUNNING", "SERVER_STARTED");
            Log.i(TAG, "Servidor escuchando en :" + WebServerManager.getPuerto());
        } catch (Throwable e) {
            running = false;
            reportCoreState("network", "ERROR", "SERVER_START_FAILED");
            Log.e(TAG, "WebServer.start falló", e);
        }

        // 4) Cloudflare — independiente. Nunca toca `running`.
        if (serverOk) {
            try {
                DeviceRegistryManager.registrarDispositivoEnNube(getApplicationContext(), null);
                CloudflareTunnelManager.iniciarTunel(this);
            } catch (Throwable e) {
                Log.e(TAG, "Cloudflare init falló (server sigue vivo)", e);
            }
        }

        try {
            PruxAdbEngine.get(this).startPersistentMonitoring();
        } catch (Throwable e) {
            Log.w(TAG, "ADB monitor no arrancó", e);
        }

        updateNotification();
        programarWatchdogExterno();
        startPersistenceLoop();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Reafirmar FGS en reinicios provocados por alarmas (API 34+ lo exige)
        if (intent != null && ACTION_RESTART.equals(intent.getAction())) {
            try { startForegroundCompat("Reiniciado tras cierre"); }
            catch (Throwable t) { Log.w(TAG, "startForeground en restart falló", t); }
        }
        return START_STICKY;
    }

    // ───────────────────── watchdog interno (BG thread) ─────────────────────

    private void startPersistenceLoop() {
        cancelPersistence();
        persistenceFuture = recoveryExec.scheduleWithFixedDelay(() -> {
            if (!serviceActive) return;
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                verifyAndRecoverComponents();
            } catch (Throwable t) {
                Log.e(TAG, "verifyAndRecoverComponents excepción", t);
            }
        }, PERSISTENCE_CHECK_MS, PERSISTENCE_CHECK_MS, TimeUnit.MILLISECONDS);
    }

    private void cancelPersistence() {
        ScheduledFuture<?> f = persistenceFuture;
        persistenceFuture = null;
        if (f != null) f.cancel(false);
    }

    private void verifyAndRecoverComponents() {
        // Servidor
        try {
            if (!WebServerManager.isRunning()) {
                Log.w(TAG, "Watchdog: WebServer caído, rearmando");
                WebServerManager.start(getApplicationContext());
                running = true;
                updateNotification();
            }
        } catch (Throwable e) {
            running = false;
            Log.e(TAG, "Watchdog: server recovery falló", e);
        }

        // Cloudflare — sólo si el server está sano
        if (running) {
            try {
                if (!CloudflareTunnelManager.isRequested()) {
                    CloudflareTunnelManager.iniciarTunel(getApplicationContext());
                }
            } catch (Throwable e) {
                Log.w(TAG, "Watchdog: Cloudflare recovery falló", e);
            }
        }

        // ADB
        try {
            PruxAdbEngine.get(getApplicationContext()).startPersistentMonitoring();
        } catch (Throwable e) {
            Log.w(TAG, "Watchdog: ADB monitor", e);
        }

        // Cámara
        try {
            if (PruxPrefs.isCameraOn()) {
                CameraService svc = CameraService.getInstance();
                if (svc == null) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastCameraRecoveryAttempt >= CAMERA_RECOVERY_COOLDOWN_MS) {
                        lastCameraRecoveryAttempt = now;
                        try {
                            ContextCompat.startForegroundService(
                                    getApplicationContext(),
                                    new Intent(getApplicationContext(), CameraService.class));
                        } catch (Throwable t) {
                            Log.w(TAG, "Watchdog: Android bloqueó CameraService en BG", t);
                        }
                    }
                } else {
                    try {
                        svc.asegurarCamaraActiva();
                    } catch (Throwable t) {
                        Log.w(TAG, "Watchdog: asegurarCamaraActiva lanzó", t);
                    }
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "Watchdog: cámara", e);
        }

        // Audio
        try {
            int modo = PruxPrefs.getAudioMode();
            if (modo != 0) {
                WebServer ws = WebServerManager.get();
                if (ws != null && !ws.isAudioActivo()) {
                    Log.w(TAG, "Watchdog: audio caído (modo=" + modo + ")");
                    ws.rearmarAudio(modo);
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "Watchdog: audio", e);
        }
    }

    // ───────────────────── onTaskRemoved (fix real) ─────────────────────

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        try {
            Context app = getApplicationContext();
            Intent restartIntent = new Intent(app, ServerService.class)
                    .setAction(ACTION_RESTART);
            PendingIntent restart = PendingIntent.getForegroundService(
                    app, 701, restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            AlarmManager am = (AlarmManager) app.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                long trigger = System.currentTimeMillis() + 3_000L;
                if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, restart);
                } else {
                    am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, trigger, restart);
                }
            }
            // Reforzar el watchdog externo desde ya
            programarWatchdogExterno();
            Log.i(TAG, "onTaskRemoved: restart FGS programado + watchdog externo");
        } catch (Throwable error) {
            Log.w(TAG, "onTaskRemoved: no se pudo programar restart", error);
        }
        super.onTaskRemoved(rootIntent);
    }

    // ───────────────────── watchdog externo ─────────────────────

    private void programarWatchdogExterno() {
        try {
            Intent i = new Intent(this, ServerWatchdogReceiver.class);
            PendingIntent pi = PendingIntent.getBroadcast(
                    this, 0xB007, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            long when = System.currentTimeMillis() + EXTERNAL_WATCHDOG_MS;
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            }
        } catch (Throwable t) {
            Log.w(TAG, "watchdog externo no programado", t);
        }
    }

    // ───────────────────── Recoveries ─────────────────────

    private void registerRecoveries() {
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
                return true;
            } catch (Throwable e) {
                Log.e(TAG, "Recovery network falló", e);
                return false;
            }
        });

        core.recovery().register("camera", () -> {
            if (!serviceActive) return false;
            if (!PruxPrefs.isCameraOn()) return true;
            try {
                CameraService svc = CameraService.getInstance();
                if (svc == null) {
                    ContextCompat.startForegroundService(
                            getApplicationContext(),
                            new Intent(getApplicationContext(), CameraService.class));
                    return true;
                }
                svc.iniciarCamara();
                return svc.asegurarCamaraActivaWrapper();
            } catch (Throwable t) {
                Log.w(TAG, "Recovery camera falló", t);
                return false;
            }
        });

        core.recovery().register("audio", () -> {
            if (!serviceActive) return false;
            int modo = PruxPrefs.getAudioMode();
            if (modo == 0) return true;
            WebServer ws = WebServerManager.get();
            if (ws == null) return false;
            try {
                ws.rearmarAudio(modo);
                // Dar margen a que el AudioRecord asíncrono arranque
                try { Thread.sleep(AUDIO_REARM_SETTLE_MS); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
                return ws.isAudioActivo();
            } catch (Throwable t) {
                Log.w(TAG, "Recovery audio falló", t);
                return false;
            }
        });
    }

    // ───────────────────── onDestroy ─────────────────────

    @Override
    public void onDestroy() {
        running = false;
        serviceActive = false;
        cancelPersistence();

        reportCoreState("network", "STOPPED", "SERVER_DESTROYED");
        PruxCore core = PruxCore.get();
        if (core != null) {
            core.recovery().unregister("network");
            core.recovery().unregister("camera");
            core.recovery().unregister("audio");
        }

        try { WebServerManager.stop(); } catch (Throwable ignored) {}
        try { CloudflareTunnelManager.detenerTunel(); } catch (Throwable ignored) {}

        releaseCpuLock();
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }

        recoveryExec.shutdownNow();
        Log.w(TAG, "ServerService destruido");
        super.onDestroy();
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        Log.w(TAG, "onLowMemory: intentando liberar recursos");
        try { WebServerManager.stop(); } catch (Throwable ignored) {}
        // El watchdog interno (45s) lo revive
    }

    // ───────────────────── FGS + wakelock ─────────────────────

    private void startForegroundCompat(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 29) {
            // `specialUse` es el catch-all para agentes persistentes sideload
            int type = (Build.VERSION.SDK_INT >= 34)
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    : 0;
            if (type != 0) startForeground(NOTIFICATION_ID, n, type);
            else startForeground(NOTIFICATION_ID, n);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
        acquireCpuLock();
    }

    private void acquireCpuLock() {
        if (cpuLock != null && cpuLock.isHeld()) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "detectcamera:server");
            cpuLock.setReferenceCounted(false);
            // Timeout generoso: si morimos sin release, se libera solo
            cpuLock.acquire(10 * 60 * 1000L);
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo adquirir wakelock", t);
        }
    }

    private void releaseCpuLock() {
        try { if (cpuLock != null && cpuLock.isHeld()) cpuLock.release(); }
        catch (Throwable ignored) {}
        cpuLock = null;
    }

    // ───────────────────── Notificación ─────────────────────

    private Notification buildNotification(String text) {
        String ip = WebServerManager.get() != null
                ? "Servidor activo en :" + WebServerManager.getPuerto()
                : "Servidor local";
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("DetectCamera")
                .setContentText(text + " · " + ip)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .build();
    }

    private void updateNotification() {
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification("Servidor activo"));
        } catch (Throwable ignored) {}
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, "Servidor DetectCamera",
                        NotificationManager.IMPORTANCE_MIN));
            }
        }
    }

    private void reportCoreState(String key, String state, String event) {
        try {
            PruxCore core = PruxCore.get();
            if (core != null) core.reportComponent(key, state, event, null);
        } catch (Throwable ignored) {}
    }

    public static boolean isAlive() { return instance != null && instance.serviceActive; }
    private static volatile ServerService instance;

    @Override public IBinder onBind(Intent intent) { return null; }
}
