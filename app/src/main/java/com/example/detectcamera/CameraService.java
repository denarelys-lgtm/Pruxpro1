package com.example.detectcamera;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.util.Log;
import android.view.Surface;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;

import com.example.detectcamera.core.PruxCore;
import com.example.detectcamera.core.PruxPrefs;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Enumeration;

public class CameraService extends Service {

    private static final String TAG = "CameraService";

    private static final String CHANNEL_ID = "CameraServiceChannel";
    private static final String PROJECTION_CHANNEL_ID = "ProjectionPromptChannel";

    private static final int NOTIFICATION_ID = 1;
    private static final int PROJECTION_NOTIF_ID = 99;
    private static final int PUERTO_WEB = 8080;

    private static final long CAMERA_WATCHDOG_MS = 15_000L;
    private static final long WAKELOCK_TIMEOUT_MS = 30 * 60 * 1000L;

    private static CameraService instance;

    private WebServer webServer;

    private ScreenCaptureController screenCaptureController;
    private MediaProjection activeMediaProjection;

    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    // Hilo dedicado SOLO a procesar frames de cámara.
    // Separado del backgroundHandler (watchdog, reintentos, sesiones).
    private HandlerThread frameThread;
    private Handler frameHandler;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReaderCamera;

    private boolean camaraActiva = false;
    private boolean cameraOpening = false;

    private String selectedCameraId = "0";

    /*
     * Reintento de cámara independiente de la vida del servicio.
     */
    private final Runnable cameraRetryRunnable = () -> {
        if (PruxPrefs.isCameraOn()) {
            iniciarCamara();
        }
    };

    private void programarReintentoCamara(long delayMs) {
        if (backgroundHandler == null || !PruxPrefs.isCameraOn()) return;
        backgroundHandler.removeCallbacks(cameraRetryRunnable);
        backgroundHandler.postDelayed(cameraRetryRunnable, delayMs);
    }

    /*
     * Watchdog de cámara.
     * Corre en backgroundHandler, separado de frameHandler (que procesa imágenes).
     */
    private final Runnable cameraWatchdog = new Runnable() {
        @Override
        public void run() {
            try {
                if (PruxPrefs.isCameraOn()
                        && (!camaraActiva || cameraDevice == null || captureSession == null)
                        && !cameraOpening) {

                    Log.w(TAG, "Watchdog: cámara no operativa, reabriendo");
                    reportCoreState("camera", "ERROR", "CAMERA_WATCHDOG_RESTART");
                    iniciarCamara();
                }
            } catch (Throwable t) {
                Log.w(TAG, "Watchdog error", t);
            } finally {
                if (backgroundHandler != null) {
                    backgroundHandler.postDelayed(this, CAMERA_WATCHDOG_MS);
                }
            }
        }
    };

    public static synchronized boolean isInstanceNull() {
        return instance == null;
    }

    public static synchronized CameraService getInstance() {
        return instance;
    }

    /** Instancia viva del servicio, usada por las órdenes HTTP del panel web. */
    public static synchronized CameraService peekInstance() {
        return instance;
    }

    // =========================================================
    // LIFECYCLE
    // =========================================================

    @Override
    public void onCreate() {
        super.onCreate();

        instance = this;

        // 1) Canal + startForeground ANTES de cualquier I/O.
        //    Evita ForegroundServiceDidNotStartInTimeException.
        createNotificationChannel();
        startForegroundSeguro(false);

        // 2) Prefs con red de seguridad
        try {
            PruxPrefs.init(this);
        } catch (Throwable t) {
            Log.e(TAG, "PruxPrefs.init falló; arrancando con defaults", t);
        }

        reportCoreState("camera", "STARTING", "CAMERA_SERVICE_STARTING");

        try {
            PruxBackgroundBypass.aplicarExencionesBackground(this);
        } catch (Throwable t) {
            Log.w(TAG, "PruxBackgroundBypass falló", t);
        }

        // 3) Hilos de fondo
        backgroundThread = new HandlerThread("CameraServiceBackgroundThread",
                Process.THREAD_PRIORITY_BACKGROUND);
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());

        frameThread = new HandlerThread("CameraServiceFrameThread",
                Process.THREAD_PRIORITY_BACKGROUND);
        frameThread.start();
        frameHandler = new Handler(frameThread.getLooper());

        // 4) ServerService best-effort
        try {
            Intent serverIntent = new Intent(this, ServerService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serverIntent);
            } else {
                startService(serverIntent);
            }
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo asegurar ServerService", t);
        }

        // 5) Wakelocks CON timeout (evita drenaje si onDestroy no corre)
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "DetectCamera::ServiceWakeLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            }
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo adquirir WakeLock", t);
        }

        try {
            WifiManager wm = (WifiManager) getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                        "DetectCamera::WifiLock");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "No se pudo adquirir WifiLock", t);
        }

        // 6) Servidor HTTP fuera del hilo principal (evita sumar latencia al timeout FGS)
        backgroundHandler.post(() -> {
            try {
                iniciarServidor("", "");
            } catch (Throwable t) {
                Log.e(TAG, "iniciarServidor falló", t);
            }
        });

        reportCoreState("camera", "RUNNING", "CAMERA_SERVICE_STARTED");

        backgroundHandler.postDelayed(cameraWatchdog, CAMERA_WATCHDOG_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean esProyeccion = intent != null
                && "ACTION_START_PROJECTION".equals(intent.getAction());

        if (esProyeccion) {
            reportCoreState("capture", "STARTING", "PROJECTION_START_REQUESTED");
        }

        actualizarNotificacionYServicio(esProyeccion);

        // Las órdenes del panel web se procesan dentro del servicio. No se
        // intenta arrancar CameraService y usarlo sin esperar a onCreate().
        if (intent != null && intent.getAction() != null
                && intent.getAction().startsWith("PRUX_WEB_")) {
            String action = intent.getAction();
            if ("PRUX_WEB_CAMERA_ON".equals(action)) {
                iniciarCamara();
            } else if ("PRUX_WEB_CAMERA_OFF".equals(action)) {
                detenerCamara();
            } else if ("PRUX_WEB_CAMERA_TOGGLE".equals(action)) {
                alternarCamara();
            } else if ("PRUX_WEB_SCREEN_START".equals(action)) {
                if (webServer != null) webServer.cambiarModoPantalla(1);
                else activarCapturaPantalla();
            } else if ("PRUX_WEB_SCREEN_BYPASS".equals(action)) {
                if (webServer != null) webServer.cambiarModoPantalla(2);
                else activarCapturaPantalla();
            } else if ("PRUX_WEB_SCREEN_STOP".equals(action)) {
                if (webServer != null) webServer.cambiarModoPantalla(0);
                else detenerProyeccionPantalla();
            }
        }

        if (esProyeccion) {
            cancelarNotificacionSolicitudProyeccion();

            int resultCode = intent.getIntExtra("EXTRA_RESULT_CODE", Activity.RESULT_CANCELED);
            Intent data = intent.getParcelableExtra("EXTRA_DATA");
            iniciarProyeccionPantalla(resultCode, data);

        } else if (intent != null) {
            String user = intent.getStringExtra("USER_PARAM");
            String pass = intent.getStringExtra("PASS_PARAM");
            if (webServer != null
                    && user != null && !user.trim().isEmpty()
                    && pass != null && !pass.trim().isEmpty()) {
                webServer.setCredenciales(user, pass);
            }
        }

        // Recuperar cámara si el usuario la dejó encendida
        if (PruxPrefs.isCameraOn() && !camaraActiva) {
            iniciarCamara();
        }

        if (backgroundHandler != null) {
            backgroundHandler.removeCallbacks(cameraWatchdog);
            backgroundHandler.postDelayed(cameraWatchdog, CAMERA_WATCHDOG_MS);
        }

        // Renovar wakelock para no expirar mientras el servicio esté vivo
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
            if (wakeLock != null) {
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            }
        } catch (Throwable ignored) {}

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        reportCoreState("camera", "STOPPING", "CAMERA_SERVICE_STOPPING");

        if (backgroundHandler != null) {
            backgroundHandler.removeCallbacksAndMessages(null);
        }

        limpiarCamaraInterna();

        if (webServer != null) {
            try {
                webServer.actualizarFrameCamara(null);
            } catch (Throwable ignored) {}
        }

        if (screenCaptureController != null) {
            try {
                screenCaptureController.release();
            } catch (Throwable ignored) {}
            screenCaptureController = null;
        }

        if (activeMediaProjection != null) {
            try {
                activeMediaProjection.stop();
            } catch (Throwable ignored) {}
            activeMediaProjection = null;
        }

        try {
            WebServerManager.detachCameraService(this);
        } catch (Throwable ignored) {}
        webServer = null;

        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}

        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {}

        if (backgroundThread != null) backgroundThread.quitSafely();
        if (frameThread != null) frameThread.quitSafely();

        reportCoreState("camera", "STOPPED", "CAMERA_SERVICE_STOPPED");

        synchronized (CameraService.class) {
            if (instance == this) instance = null;
        }

        // Evita notificación huérfana con setOngoing(true) si el proceso sigue vivo
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {}

        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // =========================================================
    // FOREGROUND SERVICE
    // =========================================================

    private Notification buildNotification() {
        String ip = obtenerIpReal();
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Servidor Transmitiendo")
                .setContentText("IP: " + ip + ":" + PUERTO_WEB)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build();
    }

    /**
     * Wrapper robusto para startForeground en todas las versiones de Android.
     * - Siempre incluye SPECIAL_USE en API 29+ para que `types != 0`.
     * - Captura Throwable (no sólo SecurityException) → cubre
     *   MissingForegroundServiceTypeException en API 34.
     * - Reintenta con la combinación mínima viable.
     */
    private void startForegroundSeguro(boolean incluirProjection) {
        Notification n = buildNotification();

        if (Build.VERSION.SDK_INT < 29) {
            startForeground(NOTIFICATION_ID, n);
            return;
        }

        int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;   // base no-negociable

        try {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            }
        } catch (Throwable ignored) {}

        try {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
        } catch (Throwable ignored) {}

        if (incluirProjection && Build.VERSION.SDK_INT >= 34) {
            types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        }

        try {
            startForeground(NOTIFICATION_ID, n, types);
        } catch (Throwable t) {
            Log.e(TAG, "startForeground con tipos=" + types + " falló", t);
            try {
                startForeground(NOTIFICATION_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } catch (Throwable t2) {
                Log.e(TAG, "Fallback SPECIAL_USE también falló", t2);
                if (Build.VERSION.SDK_INT < 34) {
                    try {
                        startForeground(NOTIFICATION_ID, n);
                    } catch (Throwable t3) {
                        Log.e(TAG, "startForeground sin tipos falló", t3);
                    }
                }
            }
        }
    }

    private void actualizarNotificacionYServicio(boolean incluirMediaProjection) {
        startForegroundSeguro(incluirMediaProjection);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                NotificationChannel serviceChannel = new NotificationChannel(
                        CHANNEL_ID,
                        "Camera Service Channel",
                        NotificationManager.IMPORTANCE_LOW
                );
                NotificationChannel projChannel = new NotificationChannel(
                        PROJECTION_CHANNEL_ID,
                        "Solicitudes de Pantalla",
                        NotificationManager.IMPORTANCE_HIGH
                );
                projChannel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                manager.createNotificationChannel(serviceChannel);
                manager.createNotificationChannel(projChannel);
            }
        }
    }

    // =========================================================
    // SERVIDOR WEB
    // =========================================================

    private synchronized void iniciarServidor(String user, String pass) {
        try {
            webServer = WebServerManager.getOrStart(this);
            WebServerManager.attachCameraService(this);

            if (user != null && !user.trim().isEmpty()
                    && pass != null && !pass.trim().isEmpty()) {
                webServer.setCredenciales(user, pass);
            }

            String ip = obtenerIpReal();
            mostrarToastEnUI("Servidor Activo: http://" + ip + ":" + PUERTO_WEB);

            Intent intentIp = new Intent("com.example.detectcamera.UPDATE_IP");
            intentIp.setPackage(getPackageName());
            intentIp.putExtra("IP_ADDRESS", ip + ":" + PUERTO_WEB);
            sendBroadcast(intentIp);

        } catch (IOException e) {
            Log.e(TAG, "Error WebServer: " + e.getMessage(), e);
        }
    }

    // =========================================================
    // MEDIAPROJECTION
    // =========================================================

    public void activarCapturaPantalla() {
        if (backgroundHandler == null) return;

        backgroundHandler.post(() -> {
            if (screenCaptureController != null && screenCaptureController.isRunning()) return;

            if (MediaProjectionHelper.isPruxAdbAvailable(this)) {
                MediaProjectionHelper.preparar(this);
                MediaProjectionHelper.ejecutarComandoShell(
                        this,
                        "am start -n " + getPackageName() + "/.ProjectionActivity");
            } else {
                mostrarNotificacionSolicitudProyeccion();
            }
        });
    }

    private void mostrarNotificacionSolicitudProyeccion() {
        Intent pIntent = new Intent(this, ProjectionActivity.class);
        pIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, pIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, PROJECTION_CHANNEL_ID)
                .setContentTitle("Solicitud de Transmisión de Pantalla")
                .setContentText("Toca aquí para autorizar la captura de pantalla.")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(pendingIntent, true)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build();

        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(PROJECTION_NOTIF_ID, notification);
    }

    private void cancelarNotificacionSolicitudProyeccion() {
        NotificationManager nm =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(PROJECTION_NOTIF_ID);
    }

    private synchronized void iniciarProyeccionPantalla(int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            reportCoreState("capture", "WAITING_PERMISSION", "SCREEN_CAPTURE_PERMISSION_NOT_GRANTED");
            return;
        }

        detenerProyeccionPantalla();

        MediaProjectionManager projectionManager = (MediaProjectionManager)
                getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (projectionManager == null) return;

        try {
            // Reafirmar FGS con MEDIA_PROJECTION justo antes de getMediaProjection.
            startForegroundSeguro(true);

            MediaProjection mediaProjection =
                    projectionManager.getMediaProjection(resultCode, data);

            if (mediaProjection == null) {
                reportCoreState("capture", "ERROR", "PROJECTION_NULL");
                return;
            }

            this.activeMediaProjection = mediaProjection;
            screenCaptureController = new ScreenCaptureController(this, mediaProjection, webServer);
            screenCaptureController.start();

            reportCoreState("capture", "RUNNING", "SCREEN_CAPTURE_STARTED");
            Log.i(TAG, "Nueva sesión de MediaProjection iniciada");

        } catch (SecurityException e) {
            // Típico en API 34 cuando el FGS no tiene el tipo MEDIA_PROJECTION activo.
            reportCoreState("capture", "ERROR", "PROJECTION_SECURITY_DENIED");
            Log.e(TAG, "getMediaProjection rechazado por el sistema", e);
            cancelarNotificacionSolicitudProyeccion();
            mostrarNotificacionSolicitudProyeccion();
        } catch (Throwable t) {
            reportCoreState("capture", "ERROR", "PROJECTION_FAILED");
            Log.e(TAG, "getMediaProjection falló", t);
        }
    }

    public synchronized MediaProjection getMediaProjection() {
        return this.activeMediaProjection;
    }

    public synchronized void detenerProyeccionPantalla() {
        if (screenCaptureController != null) {
            try {
                screenCaptureController.release();
            } catch (Throwable ignored) {}
            screenCaptureController = null;
        }

        if (activeMediaProjection != null) {
            try {
                activeMediaProjection.stop();
            } catch (Throwable ignored) {}
            activeMediaProjection = null;
        }

        actualizarNotificacionYServicio(false);
        reportCoreState("capture", "STOPPED", "SCREEN_CAPTURE_STOPPED");
        Log.i(TAG, "Proyección detenida");
    }

    // =========================================================
    // CÁMARA
    // =========================================================

    /**
     * Abre la cámara. NO modifica PruxPrefs.isCameraOn().
     * El estado deseado es responsabilidad exclusiva del usuario
     * (iniciarCamara/detenerCamara/alternarCamara desde la UI).
     */
    public synchronized void iniciarCamara() {
        if (!PruxPrefs.isCameraOn()) {
            Log.d(TAG, "iniciarCamara ignorado: pref OFF");
            return;
        }

        if (camaraActiva && cameraDevice != null && captureSession != null) return;
        if (cameraOpening) return;

        limpiarCamaraInterna();

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {

            if (MediaProjectionHelper.isPruxAdbAvailable(this)) {
                try {
                    MediaProjectionHelper.ejecutarComandoShell(this,
                            "pm grant " + getPackageName() + " android.permission.CAMERA");
                    Log.i(TAG, "Se solicitó revalidar CAMERA vía ADB");
                } catch (Throwable t) {
                    Log.w(TAG, "ADB grant CAMERA falló", t);
                }
                programarReintentoCamara(5000L);
            } else {
                reportCoreState("camera", "PERMISSION_DENIED", "CAMERA_PERMISSION_MISSING");
            }
            return;
        }

        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            reportCoreState("camera", "ERROR", "CAMERA_MANAGER_UNAVAILABLE");
            programarReintentoCamara(5000L);
            return;
        }

        try {
            String[] cameraIds = manager.getCameraIdList();
            if (cameraIds == null || cameraIds.length == 0) {
                reportCoreState("camera", "ERROR", "NO_CAMERAS_AVAILABLE");
                programarReintentoCamara(10_000L);
                return;
            }

            boolean selectedExists = false;
            for (String id : cameraIds) {
                if (id.equals(selectedCameraId)) { selectedExists = true; break; }
            }
            if (!selectedExists) selectedCameraId = cameraIds[0];

            // YUV_420_888 es el único formato GARANTIZADO en Camera2
            // independientemente del hardware level. JPEG en TEMPLATE_PREVIEW
            // falla silenciosamente en gama baja.
            imageReaderCamera = ImageReader.newInstance(
                    640, 480, ImageFormat.YUV_420_888, 2);

            imageReaderCamera.setOnImageAvailableListener(
                    reader -> procesarFrameCamara(reader),
                    frameHandler);   // hilo dedicado: no bloquea watchdog ni sesiones

            cameraOpening = true;

            manager.openCamera(selectedCameraId,
                    new CameraDevice.StateCallback() {

                        @Override
                        public void onOpened(@NonNull CameraDevice camera) {
                            synchronized (CameraService.this) {
                                if (!PruxPrefs.isCameraOn()) {
                                    cameraOpening = false;
                                    try { camera.close(); } catch (Exception ignored) {}
                                    return;
                                }
                                cameraDevice = camera;
                                crearSesionCapturaCamara();
                            }
                        }

                        @Override
                        public void onDisconnected(@NonNull CameraDevice camera) {
                            Log.w(TAG, "Cámara desconectada; se intentará recuperar");
                            try { camera.close(); } catch (Exception ignored) {}

                            synchronized (CameraService.this) {
                                if (cameraDevice == camera) cameraDevice = null;
                                captureSession = null;
                                camaraActiva = false;
                                cameraOpening = false;
                            }

                            reportCoreState("camera", "ERROR", "CAMERA_DISCONNECTED");
                            programarReintentoCamara(5000L);
                        }

                        @Override
                        public void onError(@NonNull CameraDevice camera, int error) {
                            Log.e(TAG, "CameraDevice error=" + error);
                            try { camera.close(); } catch (Exception ignored) {}

                            synchronized (CameraService.this) {
                                if (cameraDevice == camera) cameraDevice = null;
                                captureSession = null;
                                camaraActiva = false;
                                cameraOpening = false;
                            }

                            reportCoreState("camera", "ERROR", "CAMERA_ERROR_" + error);
                            programarReintentoCamara(5000L);
                        }

                    },
                    backgroundHandler);

            actualizarNotificacionYServicio(
                    screenCaptureController != null && screenCaptureController.isRunning());

        } catch (SecurityException e) {
            cameraOpening = false;
            camaraActiva = false;
            Log.e(TAG, "Android rechazó abrir la cámara", e);
            reportCoreState("camera", "PERMISSION_DENIED", "CAMERA_OPEN_SECURITY_EXCEPTION");

        } catch (Exception e) {
            cameraOpening = false;
            camaraActiva = false;
            Log.e(TAG, "Error abriendo cámara", e);
            reportCoreState("camera", "ERROR", "CAMERA_OPEN_FAILED");
            programarReintentoCamara(5000L);
        }
    }

    /**
     * Procesa un frame YUV_420_888 → NV21 → JPEG.
     * Corre en frameHandler, separado de backgroundHandler.
     */
    private void procesarFrameCamara(ImageReader reader) {
        Image img = null;
        try {
            img = reader.acquireLatestImage();
            if (img == null) return;

            if (!PruxPrefs.isCameraOn()) {
                img.close();
                return;
            }

            int width = img.getWidth();
            int height = img.getHeight();
            byte[] nv21 = yuv420ToNv21(img, width, height);
            img.close();
            img = null;

            YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
            ByteArrayOutputStream jpg = new ByteArrayOutputStream();
            yuv.compressToJpeg(new Rect(0, 0, width, height), 75, jpg);

            WebServer server = webServer;
            if (server != null && PruxPrefs.isCameraOn()) {
                server.actualizarFrameCamara(jpg.toByteArray());
            }

        } catch (Throwable e) {
            Log.e(TAG, "Error frame cámara", e);
        } finally {
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Conversión correcta de YUV_420_888 a NV21 respetando rowStride/pixelStride.
     * Ignorar estos campos produce frames con colores corruptos en muchos OEMs.
     */
    private static byte[] yuv420ToNv21(Image image, int width, int height) {
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yB = planes[0].getBuffer();
        ByteBuffer uB = planes[1].getBuffer();
        ByteBuffer vB = planes[2].getBuffer();

        int yRowStride = planes[0].getRowStride();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();

        byte[] nv21 = new byte[width * height + 2 * (width / 2) * (height / 2)];
        int pos = 0;

        // Y
        if (yRowStride == width) {
            yB.get(nv21, 0, width * height);
            pos = width * height;
        } else {
            for (int row = 0; row < height; row++) {
                yB.position(row * yRowStride);
                yB.get(nv21, pos, width);
                pos += width;
            }
        }

        // VU interleaved
        int posVU = pos;
        for (int row = 0; row < height / 2; row++) {
            for (int col = 0; col < width / 2; col++) {
                int i = row * uvRowStride + col * uvPixelStride;
                nv21[posVU++] = vB.get(i);   // V
                nv21[posVU++] = uB.get(i);   // U
            }
        }

        return nv21;
    }

    private synchronized void crearSesionCapturaCamara() {
        if (cameraDevice == null || imageReaderCamera == null || !PruxPrefs.isCameraOn()) {
            cameraOpening = false;
            return;
        }

        try {
            Surface surface = imageReaderCamera.getSurface();
            CaptureRequest.Builder builder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(surface);

            cameraDevice.createCaptureSession(
                    Collections.singletonList(surface),
                    new CameraCaptureSession.StateCallback() {

                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            synchronized (CameraService.this) {
                                if (!PruxPrefs.isCameraOn() || cameraDevice == null) {
                                    try { session.close(); } catch (Exception ignored) {}
                                    cameraOpening = false;
                                    return;
                                }

                                captureSession = session;
                                try {
                                    session.setRepeatingRequest(builder.build(), null,
                                            backgroundHandler);
                                    cameraOpening = false;
                                    camaraActiva = true;
                                    reportCoreState("camera", "RUNNING", "CAMERA_STARTED");
                                    Log.i(TAG, "Cámara abierta y sesión activa");
                                } catch (Exception e) {
                                    Log.e(TAG, "Error en setRepeatingRequest", e);
                                    captureSession = null;
                                    camaraActiva = false;
                                    cameraOpening = false;
                                    try { session.close(); } catch (Exception ignored) {}
                                    reportCoreState("camera", "ERROR",
                                            "CAMERA_REPEATING_REQUEST_FAILED");
                                    programarReintentoCamara(5000L);
                                }
                            }
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                            try { session.close(); } catch (Exception ignored) {}
                            synchronized (CameraService.this) {
                                captureSession = null;
                                camaraActiva = false;
                                cameraOpening = false;
                            }
                            reportCoreState("camera", "ERROR",
                                    "CAMERA_SESSION_CONFIGURE_FAILED");
                            programarReintentoCamara(5000L);
                        }

                    },
                    backgroundHandler);

        } catch (Exception e) {
            cameraOpening = false;
            camaraActiva = false;
            Log.e(TAG, "Error creando sesión cámara", e);
            reportCoreState("camera", "ERROR", "CAMERA_SESSION_EXCEPTION");
            programarReintentoCamara(5000L);
        }
    }

    /**
     * Apagado manual. Sí modifica la preferencia.
     */
    public synchronized void detenerCamara() {
        PruxPrefs.setCameraOn(false);

        if (backgroundHandler != null) {
            backgroundHandler.removeCallbacks(cameraRetryRunnable);
        }

        limpiarCamaraInterna();

        if (webServer != null) {
            try { webServer.actualizarFrameCamara(null); } catch (Throwable ignored) {}
        }

        actualizarNotificacionYServicio(
                screenCaptureController != null && screenCaptureController.isRunning());

        reportCoreState("camera", "STOPPED", "CAMERA_STOPPED");
    }

    /**
     * Libera hardware sin tocar la preferencia.
     */
    private synchronized void limpiarCamaraInterna() {
        cameraOpening = false;

        try { if (captureSession != null) captureSession.close(); } catch (Exception ignored) {}
        try { if (cameraDevice != null) cameraDevice.close(); } catch (Exception ignored) {}
        try { if (imageReaderCamera != null) imageReaderCamera.close(); } catch (Exception ignored) {}

        captureSession = null;
        cameraDevice = null;
        imageReaderCamera = null;
        camaraActiva = false;
    }

    public synchronized void asegurarCamaraActiva() {
        if (!PruxPrefs.isCameraOn()) return;
        if (camaraActiva && cameraDevice != null && captureSession != null) return;
        if (cameraOpening) return;

        Log.w(TAG, "asegurarCamaraActiva: recuperando cámara");
        iniciarCamara();
    }

    public synchronized boolean asegurarCamaraActivaWrapper() {
        asegurarCamaraActiva();
        return camaraActiva && cameraDevice != null && captureSession != null;
    }

    /**
     * Alterna cámara frontal/trasera SIN tocar la preferencia.
     */
    public synchronized void alternarCamara() {
        if (!PruxPrefs.isCameraOn()) return;

        limpiarCamaraInterna();
        selectedCameraId = "0".equals(selectedCameraId) ? "1" : "0";
        iniciarCamara();
    }

    // =========================================================
    // UTILIDADES
    // =========================================================

    public String obtenerIpReal() {
        try {
            for (Enumeration<NetworkInterface> en =
                 NetworkInterface.getNetworkInterfaces(); en.hasMoreElements(); ) {

                NetworkInterface intf = en.nextElement();
                for (Enumeration<InetAddress> enumIpAddr =
                     intf.getInetAddresses(); enumIpAddr.hasMoreElements(); ) {

                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress()
                            && inetAddress.getAddress().length == 4) {
                        return inetAddress.getHostAddress();
                    }
                }
            }
        } catch (Exception ex) {
            Log.e(TAG, "Error obteniendo IP: " + ex.getMessage());
        }
        return "127.0.0.1";
    }

    private void mostrarToastEnUI(String mensaje) {
        try {
            new Handler(Looper.getMainLooper()).post(() ->
                    Toast.makeText(getApplicationContext(), mensaje, Toast.LENGTH_LONG).show());
        } catch (Throwable ignored) {}
    }

    private void reportCoreState(String key, String state, String event) {
        PruxCore core = PruxCore.get();
        if (core == null) return;

        try {
            if ("ERROR".equalsIgnoreCase(state) || "FAILED".equalsIgnoreCase(state)) {
                core.reportComponent(key, state, event, null);
            } else {
                core.setState(key, state);
                if (event != null) {
                    core.publish(event, "CameraService", null);
                }
            }
        } catch (Throwable ignored) {}
    }
}
