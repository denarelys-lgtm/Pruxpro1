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
import android.util.Log;
import android.view.Surface;
import android.widget.Toast;
import androidx.annotation.NonNull;
import com.example.detectcamera.core.PruxCore;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Enumeration;

public class CameraService extends Service {

    private static final String CHANNEL_ID = "CameraServiceChannel";
    private static final String PROJECTION_CHANNEL_ID = "ProjectionPromptChannel";
    private static final int NOTIFICATION_ID = 1;
    private static final int PROJECTION_NOTIF_ID = 99;
    private static final int PUERTO_WEB = 8080;

    // === Reintentos cámara ===
    private static final int MAX_REINTENTOS_CAMARA = 5;
    private static final long DELAY_REINTENTO_BASE_MS = 1500;
    private static final long DELAY_REINTENTO_MAX_MS = 60_000;
    private static final long DELAY_MODO_LENTO_MS = 60_000;

    private static CameraService instance;

    private WebServer webServer;
    private ScreenCaptureController screenCaptureController;
    private MediaProjection activeMediaProjection;

    private HandlerThread backgroundThread;
    private Handler backgroundHandler;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReaderCamera;
    private volatile boolean camaraActiva = false;
    private volatile boolean camaraAbriendo = false;
    private volatile boolean detencionVoluntaria = false;
    private volatile boolean modoLentoCamara = false;
    private int reintentosCamara = 0;
    private int camaraGeneracion = 0;
    private String selectedCameraId = "0";

    public static synchronized boolean isInstanceNull() {
        return instance == null;
    }

    public static synchronized CameraService getInstance() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        reportCoreState("camera", "STARTING", "CAMERA_SERVICE_STARTING");
        createNotificationChannel();

        PruxBackgroundBypass.aplicarExencionesBackground(this);

        try {
            Intent serverIntent = new Intent(this, ServerService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serverIntent);
            } else {
                startService(serverIntent);
            }
        } catch (Throwable t) {
            Log.w("CameraService", "No se pudo asegurar ServerService", t);
        }

        backgroundThread = new HandlerThread("CameraServiceBackgroundThread");
        backgroundThread.start();
        backgroundHandler = new Handler(backgroundThread.getLooper());

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DetectCamera::ServiceWakeLock");
            wakeLock.acquire();
        }

        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DetectCamera::WifiLock");
            wifiLock.acquire();
        }

        iniciarServidor("", "");
        reportCoreState("camera", "RUNNING", "CAMERA_SERVICE_STARTED");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean esProyeccion = intent != null && "ACTION_START_PROJECTION".equals(intent.getAction());
        if (esProyeccion) reportCoreState("capture", "STARTING", "PROJECTION_START_REQUESTED");

        actualizarNotificacionYServicio(esProyeccion);

        if (esProyeccion) {
            cancelarNotificacionSolicitudProyeccion();
            int resultCode = intent.getIntExtra("EXTRA_RESULT_CODE", Activity.RESULT_CANCELED);
            Intent data = intent.getParcelableExtra("EXTRA_DATA");
            iniciarProyeccionPantalla(resultCode, data);
        } else if (intent != null) {
            String user = intent.getStringExtra("USER_PARAM");
            String pass = intent.getStringExtra("PASS_PARAM");
            if (webServer != null && user != null && !user.trim().isEmpty()
                    && pass != null && !pass.trim().isEmpty()) {
                webServer.setCredenciales(user, pass);
            }
        }

        return START_STICKY;
    }

    private void actualizarNotificacionYServicio(boolean incluirMediaProjection) {
        String ip = obtenerIpReal();
        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Servidor Transmitiendo")
                .setContentText("IP: " + ip + ":" + PUERTO_WEB)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int types = 0;

            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            }

            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    // Android 10 o superior
    if (incluirMediaProjection) {
        types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
    }

    startForeground(
        NOTIFICATION_ID,
        notification,
        types
    );

} else {
    // Android 9, 8, 7 y anteriores
    startForeground(
        NOTIFICATION_ID,
        notification
    );
}

            if (Build.VERSION.SDK_INT >= 34) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            }

            try {
                if (types != 0) {
                    startForeground(NOTIFICATION_ID, notification, types);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
            } catch (SecurityException e) {
                PruxBackgroundBypass.aplicarExencionesBackground(this);
                try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                    } else {
                        startForeground(NOTIFICATION_ID, notification);
                    }
                } catch (Exception ex) {
                    startForeground(NOTIFICATION_ID, notification);
                }
            }
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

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
            Log.e("CameraService", "Error WebServer: " + e.getMessage(), e);
        }
    }

    public void activarCapturaPantalla() {
        backgroundHandler.post(() -> {
            if (screenCaptureController != null && screenCaptureController.isRunning()) return;

            if (MediaProjectionHelper.isPruxAdbAvailable(this)) {
                MediaProjectionHelper.preparar(this);
                MediaProjectionHelper.ejecutarComandoShell(this, "am start -n " + getPackageName() + "/.ProjectionActivity");
            } else {
                mostrarNotificacionSolicitudProyeccion();
            }
        });
    }

    private void mostrarNotificacionSolicitudProyeccion() {
        Intent pIntent = new Intent(this, ProjectionActivity.class);
        pIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, pIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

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

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(PROJECTION_NOTIF_ID, notification);
        }
    }

    private void cancelarNotificacionSolicitudProyeccion() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(PROJECTION_NOTIF_ID);
        }
    }

    private synchronized void iniciarProyeccionPantalla(int resultCode, Intent data) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            reportCoreState("capture", "WAITING_PERMISSION", "SCREEN_CAPTURE_PERMISSION_NOT_GRANTED");
            return;
        }

        detenerProyeccionPantalla();

        MediaProjectionManager projectionManager =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);

        if (projectionManager != null) {
            MediaProjection mediaProjection = projectionManager.getMediaProjection(resultCode, data);
            if (mediaProjection != null) {
                this.activeMediaProjection = mediaProjection;
                screenCaptureController = new ScreenCaptureController(this, mediaProjection, webServer);
                screenCaptureController.start();
                reportCoreState("capture", "RUNNING", "SCREEN_CAPTURE_STARTED");
                Log.i("CameraService", "Nueva sesión de MediaProjection iniciada con éxito.");
            }
        }
    }

    public synchronized MediaProjection getMediaProjection() {
        return this.activeMediaProjection;
    }

    public synchronized void detenerProyeccionPantalla() {
        if (screenCaptureController != null) {
            screenCaptureController.release();
            screenCaptureController = null;
        }
        if (activeMediaProjection != null) {
            try {
                activeMediaProjection.stop();
            } catch (Exception ignored) {}
            activeMediaProjection = null;
        }
        actualizarNotificacionYServicio(false);
        reportCoreState("capture", "STOPPED", "SCREEN_CAPTURE_STOPPED");
        Log.i("CameraService", "Proyección de pantalla detenida y recursos liberados por completo.");
    }

    // ================= CÁMARA =================

    public synchronized void iniciarCamara() {
        if (camaraActiva || camaraAbriendo) return;
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w("CameraService", "Permiso de cámara no concedido");
            return;
        }
        if (backgroundHandler == null) {
            Log.w("CameraService", "backgroundHandler nulo, no se puede iniciar cámara");
            return;
        }

        // Limpieza defensiva de restos de intentos anteriores
        liberarRecursosCamara();

        camaraAbriendo = true;
        detencionVoluntaria = false;
        final int generacion = ++camaraGeneracion;

        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            camaraAbriendo = false;
            programarReintentoCamara();
            return;
        }

        try {
            imageReaderCamera = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2);
            imageReaderCamera.setOnImageAvailableListener(reader -> {
                Image img = null;
                try {
                    img = reader.acquireLatestImage();
                    if (img != null) {
                        ByteBuffer buffer = img.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buffer.remaining()];
                        buffer.get(bytes);
                        if (webServer != null) {
                            webServer.actualizarFrameCamara(bytes);
                        }
                    }
                } catch (Exception e) {
                    Log.e("CameraService", "Error frame cámara", e);
                } finally {
                    if (img != null) img.close();
                }
            }, backgroundHandler);

            manager.openCamera(selectedCameraId, new CameraDevice.StateCallback() {

                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    if (generacion != camaraGeneracion) {
                        try { camera.close(); } catch (Exception ignored) {}
                        return;
                    }
                    cameraDevice = camera;
                    camaraAbriendo = false;
                    camaraActiva = true;
                    reintentosCamara = 0;
                    modoLentoCamara = false;
                    crearSesionCapturaCamara(generacion);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());
                    Log.i("CameraService", "Cámara abierta (id=" + selectedCameraId + ")");
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    try { camera.close(); } catch (Exception ignored) {}
                    if (generacion != camaraGeneracion) return;

                    Log.w("CameraService", "Cámara desconectada, se intentará recuperar");
                    if (cameraDevice == camera) cameraDevice = null;
                    limpiarSesion();
                    camaraActiva = false;
                    camaraAbriendo = false;
                    if (webServer != null) webServer.actualizarFrameCamara(null);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());
                    programarReintentoCamara();
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    Log.e("CameraService", "onError cámara: " + descripcionErrorCamara(error));
                    try { camera.close(); } catch (Exception ignored) {}
                    if (generacion != camaraGeneracion) return;

                    if (cameraDevice == camera) cameraDevice = null;
                    limpiarSesion();
                    camaraActiva = false;
                    camaraAbriendo = false;
                    if (webServer != null) webServer.actualizarFrameCamara(null);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());

                    if (error == CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) {
                        Log.w("CameraService", "Cámara deshabilitada por política. No se reintentará.");
                        return;
                    }
                    programarReintentoCamara();
                }
            }, backgroundHandler);

        } catch (Exception e) {
            Log.e("CameraService", "Error abriendo cámara: " + e.getMessage(), e);
            camaraAbriendo = false;
            camaraActiva = false;
            liberarRecursosCamara();
            programarReintentoCamara();
        }
    }

    private void crearSesionCapturaCamara(int generacion) {
        if (cameraDevice == null || imageReaderCamera == null) return;

        try {
            Surface surface = imageReaderCamera.getSurface();
            CaptureRequest.Builder builder =
                    cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(surface);

            cameraDevice.createCaptureSession(Collections.singletonList(surface),
                    new CameraCaptureSession.StateCallback() {

                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    if (generacion != camaraGeneracion) {
                        try { session.close(); } catch (Exception ignored) {}
                        return;
                    }
                    captureSession = session;
                    try {
                        session.setRepeatingRequest(builder.build(), null, backgroundHandler);
                        Log.i("CameraService", "Sesión cámara configurada OK");
                    } catch (Exception e) {
                        Log.e("CameraService", "setRepeatingRequest falló: " + e.getMessage(), e);
                        try { session.close(); } catch (Exception ignored) {}
                        captureSession = null;
                        camaraActiva = false;
                        if (webServer != null) webServer.actualizarFrameCamara(null);
                        actualizarNotificacionYServicio(
                                screenCaptureController != null && screenCaptureController.isRunning());
                        programarReintentoCamara();
                    }
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    Log.e("CameraService", "onConfigureFailed: configuración de sesión fallida");
                    try { session.close(); } catch (Exception ignored) {}
                    if (generacion != camaraGeneracion) return;

                    captureSession = null;
                    camaraActiva = false;
                    if (webServer != null) webServer.actualizarFrameCamara(null);
                    actualizarNotificacionYServicio(
                            screenCaptureController != null && screenCaptureController.isRunning());
                    programarReintentoCamara();
                }
            }, backgroundHandler);

        } catch (Exception e) {
            Log.e("CameraService", "Error creando sesión cámara: " + e.getMessage(), e);
            captureSession = null;
            camaraActiva = false;
            programarReintentoCamara();
        }
    }

    private void limpiarSesion() {
        try {
            if (captureSession != null) captureSession.close();
        } catch (Exception ignored) {}
        captureSession = null;
    }

    private void liberarRecursosCamara() {
        limpiarSesion();
        try {
            if (cameraDevice != null) cameraDevice.close();
        } catch (Exception ignored) {}
        cameraDevice = null;
        try {
            if (imageReaderCamera != null) imageReaderCamera.close();
        } catch (Exception ignored) {}
        imageReaderCamera = null;
    }

    private void programarReintentoCamara() {
        if (detencionVoluntaria || backgroundHandler == null) return;

        final long delay;
        if (reintentosCamara < MAX_REINTENTOS_CAMARA) {
            reintentosCamara++;
            // 1.5s, 3s, 6s, 12s, 24s (cap a 60s)
            delay = Math.min(
                    DELAY_REINTENTO_BASE_MS * (1L << (reintentosCamara - 1)),
                    DELAY_REINTENTO_MAX_MS);
            Log.i("CameraService", "Reintento rápido #" + reintentosCamara + " en " + delay + "ms");
        } else {
            if (!modoLentoCamara) {
                modoLentoCamara = true;
                Log.w("CameraService", "Cámara: entrando en modo lento (" + DELAY_MODO_LENTO_MS + "ms)");
            }
            delay = DELAY_MODO_LENTO_MS;
            Log.i("CameraService", "Reintento lento en " + delay + "ms");
        }

        backgroundHandler.postDelayed(() -> {
            if (!detencionVoluntaria && !camaraActiva && !camaraAbriendo) {
                iniciarCamara();
            }
        }, delay);
    }

    private String descripcionErrorCamara(int error) {
        switch (error) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
                return "ERROR_CAMERA_IN_USE (otra app tiene la cámara)";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                return "ERROR_MAX_CAMERAS_IN_USE (demasiadas cámaras abiertas)";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
                return "ERROR_CAMERA_DISABLED (bloqueada por política)";
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
                return "ERROR_CAMERA_DEVICE (fallo fatal del dispositivo)";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                return "ERROR_CAMERA_SERVICE (fallo del servicio de cámara)";
            default:
                return "ERROR_DESCONOCIDO(" + error + ")";
        }
    }

    public synchronized void detenerCamara() {
        detencionVoluntaria = true;
        camaraGeneracion++;
        camaraAbriendo = false;
        camaraActiva = false;
        reintentosCamara = 0;
        modoLentoCamara = false;

        liberarRecursosCamara();

        if (webServer != null) {
            webServer.actualizarFrameCamara(null);
        }
        actualizarNotificacionYServicio(
                screenCaptureController != null && screenCaptureController.isRunning());
        Log.i("CameraService", "Cámara detenida y recursos liberados");
    }

    public synchronized void alternarCamara() {
        boolean estabaActiva = camaraActiva;
        detenerCamara();
        selectedCameraId = "0".equals(selectedCameraId) ? "1" : "0";
        if (estabaActiva) iniciarCamara();
    }

    public String obtenerIpReal() {
        try {
            for (Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces(); en.hasMoreElements();) {
                NetworkInterface intf = en.nextElement();
                for (Enumeration<InetAddress> enumIpAddr = intf.getInetAddresses(); enumIpAddr.hasMoreElements();) {
                    InetAddress inetAddress = enumIpAddr.nextElement();
                    if (!inetAddress.isLoopbackAddress() && inetAddress.getAddress().length == 4) {
                        return inetAddress.getHostAddress();
                    }
                }
            }
        } catch (Exception ex) {
            Log.e("CameraService", "Error obteniendo IP: " + ex.getMessage());
        }
        return "127.0.0.1";
    }

    private void mostrarToastEnUI(String mensaje) {
        new Handler(Looper.getMainLooper()).post(() ->
                Toast.makeText(getApplicationContext(), mensaje, Toast.LENGTH_LONG).show());
    }

    @Override
    public void onDestroy() {
        reportCoreState("camera", "STOPPING", "CAMERA_SERVICE_STOPPING");
        detenerCamara();
        detenerProyeccionPantalla();
        reportCoreState("camera", "STOPPED", "CAMERA_SERVICE_STOPPED");

        WebServerManager.detachCameraService(this);
        webServer = null;

        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (backgroundThread != null) backgroundThread.quitSafely();

        synchronized (CameraService.class) {
            if (instance == this) {
                instance = null;
            }
        }

        super.onDestroy();
    }

    private void reportCoreState(String key, String state, String event) {
        PruxCore core = PruxCore.get();
        if (core != null) core.setState(key, state);
        if (core != null) core.publish(event, "CameraService", null);
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                NotificationChannel serviceChannel = new NotificationChannel(
                        CHANNEL_ID, "Camera Service Channel", NotificationManager.IMPORTANCE_LOW);

                NotificationChannel projChannel = new NotificationChannel(
                        PROJECTION_CHANNEL_ID, "Solicitudes de Pantalla", NotificationManager.IMPORTANCE_HIGH);
                projChannel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);

                manager.createNotificationChannel(serviceChannel);
                manager.createNotificationChannel(projChannel);
            }
        }
    }
}
