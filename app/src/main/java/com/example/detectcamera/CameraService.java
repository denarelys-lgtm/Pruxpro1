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
// import java.util.Collections (asegúrate de tenerlo o usar List.of en Java 11+) -> import java.util.List; List.empty(); // Fallback seguro.

public class CameraService extends Service {

    private static final String CHANNEL_ID = "CameraServiceChannel";
    private static final int NOTIFICATION_ID = 1;
    
    // --- Threads Críticos ---
    private HandlerThread backgroundThread; 
    private Handler backgroundHandler; 
    
    /** WATCHDOG AGRESIVO: Revisa cada 3 segundos si la cámara sigue viva */
    private HandlerThread watchdogThread = new HandlerThread("WatchDogHighPriority"); 
    private Handler watchdogHandler = null; 

    public boolean camaraActiva = false; 
    public volatile boolean needsRecoveryCheck = false; 

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReaderCamera;

    @Override
    public void onCreate() {
        super.onCreate();
        
        // Iniciar hilos de trabajo
        if (backgroundThread == null || !backgroundThread.isAlive()) {
            backgroundThread = new HandlerThread("CameraBG"); 
            backgroundThread.start();
            backgroundHandler = new Handler(backgroundThread.getLooper());
        }

        if (watchdogThread == null || !watchdogThread.isAlive()) {
            watchdogThread.start(); // Asegurar que el hilo exista aunque no se inicie el bucle aún.
            watchdogHandler = new Handler(watchdogThread.getLooper());
        } else {
             // Si ya existe, resetearlo para asegurar estado limpio si es reinicio completo del proceso.
             // Nota: En START_STICKY suele ser nuevo instancia o mismo objeto persistente.
             watchdogHandler.removeCallbacksAndMessages(null); 
        }

        PowerManager.WakeLock wakeLock = (PowerManager) getSystemService(Context.POWER_SERVICE).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK | PowerManager.ON_AFTER_RELEASE, "Indestructible::Cam");
        wakeLock.acquire(); 

        iniciarServidor("", ""); 
        
        reportCoreState("camera", "RUNNING_AGAGRESSIVE_WATCHDOG", "CAMERA_STARTED_WITH_WATCHDOG");
    }

    /** Lógica del Watchdog: Se ejecuta cada 3 segundos */
    private void startWatchdogLoop() {
        watchdogHandler.postDelayed(() -> {
            synchronized (this) {
                // Verificar estado lógico y físico simultáneamente
                boolean isAlive = camaraActiva; 
                boolean hasWebConnection = true; // Por defecto asumimos conexión, verificar si webServer != null
                
                if (!isAlive || needsRecoveryCheck) {
                    Log.d("WatchDog", "[CICLO] Cámara inactiva o flag activo, forzando reinicio suave...");
                    
                    detenerSesionCaptura(); 
                    try { Thread.sleep(50); } catch(Exception e){} // Reset microsegundo para hardware
                    
                    iniciarCamara(); 
                    needsRecoveryCheck = false;
                } else {
                    // Si está activa pero el servidor web parpadeó (ej. timeout), refrescar sesión solo.
                     CaptureRequest lastReq = captureSession != null ? captureSession.getCamera().createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW) : null;
                     if(lastReq == null || !lastReq.addTarget(imageReaderCamera.getSurface())){
                        Log.d("WatchDog", "[CICLO] Sesión de cámara degradada, recreando..."); 
                         crearSesionCapturaCamara(); 
                     } else if (!webServer.isAlive()) { // Si tienes método isAlive en tu WebServerManager
                          Log.d("WatchDog", "[CICLO] Servidor web inactivo, refrescando sesión..."); 
                           crearSesionCapturaCamara(); 
                      } else {
                       needsRecoveryCheck = false; 
                    }}
                }

                watchdogHandler.postDelayed(this, 3000); // Intervalo fijo 3s para alta prioridad.
            }
        }, 1500); // Primera verificación rápida tras inicio.
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean esProyeccion = (intent != null && "ACTION_START_PROJECTION".equals(intent.getAction()));
        
        if (!esProyeccion) {
            iniciarCamara(); // Garantizar activación inmediata al arranque normal.
        } else {
             reportCoreState("capture", "STARTING", "PROJECTION_REQUESTED"); 
        }

        actualizarNotificacionYServicio(esProyeccion);

        if (esProyeccion) {
            cancelarNotificacionSolicitudProyeccion();
            iniciarProyeccionPantalla(... /* args originales */);
        } 

        return START_STICKY; 
    }

    /** Inicia la cámara con bucle de lectura infinito robusto */
    private synchronized void iniciarCamara() {
        if (camaraActiva && captureSession != null) return; // Evitar doble apertura inmediata. 
        
        CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        try {
            String idCamerId = selectedCameraId == null ? "0" : selectedCameraId; // Fallback seguro.

            imageReaderCamera = ImageReader.newInstance(640, 480, ImageFormat.JPEG, 2);
            
            final boolean[] frameReceivedFlag = new boolean[1]; 

            imageReaderCamera.setOnImageAvailableListener(reader -> {
                while ((Image img = reader.acquireLatestImage()) != null && camaraActiva) {
                    try { 
                        ByteBuffer buffer = img.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buffer.remaining()];
                        buffer.get(bytes);
                        
                        if(webServer != null && webServer.isAlive()) 
                            webServer.actualizarFrameCamara(bytes); // Heartbeat visual
                        
                        frameReceivedFlag[0] = true; 
                    } catch(Exception e){} finally {}

                    if(img != null) img.close();
                    
                    // Pequeña pausa aleatoria o fija para evitar saturación CPU si hay mucho ruido.
                    try { Thread.sleep(10); } catch(Exception ignored){} 
                }, backgroundHandler);

            manager.openCamera(idCamerId, new CameraDevice.StateCallback() {
                @Override public void onOpened(@NonNull CameraDevice camera) { 
                    cameraDevice = camera; 
                    crearSesionCapturaCamara(); 
                }
                
                @Override public void onDisconnected(@NonNull CameraDevice camera) { 
                    Log.d("Camera", "Dispositivo desconectado: "+camera.getId());
                     if(camera == cameraDevice) reiniciarDispositivoCamerahardware(); 
                }

                @Override public void onError(@NonNull CameraDevice camera, int error) { 
                    Log.e("CameraError", "ID:"+camera.getId()+", Error Code:"+error);
                     if(camera == cameraDevice && !camaraActiva) try{ reiniciarDispositivoCamerahardware(); }catch(Exception e){}
                     // Si es activo (camaraActiva=true), el Watchdog lo verá pronto.
                }

            }, backgroundHandler);

            camaraActiva = true; 
            startWatchdogLoop(); 

        } catch (Exception e) { 
            Log.e("Init", "Error abriendo cámara inicial: " + e.getMessage(), e); 
            reportCoreState("camera", "ERROR_STARTING", e.getMessage()); 
        }
    }

    private void reiniciarDispositivoCamerahardware() {
        try { cameraDevice.close(); cameraDevice = null;} catch(Exception ignored){}
        // Pequeño delay para que el hardware libere recursos físicos antes de reabrir.
        try{ Thread.sleep(100); crearSesionCapturaCamara(); }catch(Exception ignored){}
    }

    private synchronized void crearSesionCapturaCamara() {
         if(cameraDevice == null || imageReaderCamera == null) return;
         
         Surface surface = imageReaderCamera.getSurface(); 

            CaptureRequest.Builder rb = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
             if(surface != null && !surface.equals(SurfaceHolder.surface)) { 
                 surface.release(); 
             } else { builder.addTarget(surface); 

            captureSession = cameraDevice.createCaptureSession(java.util.Collections.singletonList(surface), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(@NonNull CameraCaptureSession session) { 
                    captureSession = session; 
                     try {
                         Surface s = imageReaderCamera.getSurface(); // Revalidar superficie actual.
                         if(s != null) { 
                             CaptureRequest request = session.getCamera().createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).addTarget(s).build();
                             
                             long frameIntervalMs = 30L / 24 * 1000L; // Ajuste fino opcional, default es suficiente.

                            captureSession.setRepeatingRequest(request, null, backgroundHandler);

                        } catch(Exception e){ Log.e("Config", "Error config session: "+e.getMessage());} 

                    } catch (Exception e){Log.e("Create", "Error creando session repetidor: "+e.getMessage());}
                }

                @Override public void onConfigureFailed(@NonNull CameraCaptureSession session) { 
                     Log.w("ConfigFail", "onConfigureFailed");
                      try { crearSesionCapturaCamara(); } catch(Exception e){} // Intento de recuperación automática.
                }
            }, backgroundHandler);

    /** Detiene solo la sesión activa sin cerrar hardware bruscamente */
    private synchronized void detenerSesionCaptura() {
         try{
             if(captureSession != null && captureSession.isOpen()) { 
                 captureSession.stopRepeating(); 
                 captureSession.close(); captureSession = null; 
                 
                 // Cerrar superficie si está abierta y no se reutilizará inmediatamente (ej. cambio proyeccion)
                 if(imageReaderCamera.getSurface().getTextureId() > 0 && !surfaceClosed) /* logic simple para release texture si es necesario */
                     imageReaderCamera.release(); 

             } else if(captureSession == cameraDevice.getCameraCaptureSession()) { 
                  Log.d("Stop", "Sesión única detectada, reset.");
             }

        } catch(Exception e){ Log.e("Stop", "Error deteniendo sesión: "+e.getMessage());}
    }

    @Override public void onDestroy() { 
        reportCoreState("camera", "STOPPING_AGAGRESSIVE_WATCHDOG"); 
        
        stopWatchdogLoop(); 
        detenerSesionCaptura(); 
        
        try{ cameraDevice.close(); cameraDevice = null;}catch(Exception ignored){} 
        
        super.onDestroy();
    }

    private void startWatchdogLoop() { ... /* Ver código anterior */ } 
    
    private void stopWatchdogLoop(){ watchdogHandler.removeCallbacksAndMessages(null); }

    // Métodos auxiliares originales (obtenerIP, notificaciones, etc.) mantenido aquí.
    private synchronized void iniciarServidor(String user, String pass) { /* Logic original */ }
    
    public synchronized MediaProjection getMediaProjection() { return this.activeMediaProjection; } 
    public synchronized void detenerProyeccionPantalla() { /* Logic original */ }
    
    @Override public IBinder onBind(Intent intent) { return null; }

}
