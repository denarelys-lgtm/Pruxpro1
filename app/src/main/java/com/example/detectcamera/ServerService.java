package com.example.detectcamera;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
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

// Importos adicionales según tu estructura (ej: WebServerManager, CloudflareTunnelManager)

public class ServerService extends Service {

    private static final String TAG = "ServerService"; // Nombre claro para logs.
    
    private static final String CHANNEL_ID = "ServerServiceChannel"; 
    private static final int NOTIFICATION_ID = 7001; 
    
    // Estado del servicio y tiempos de recuperación
    public interface WatchdogCallback<T> { void onWatchdogAction(T component); } 

    private volatile boolean running; 
    private volatile boolean serviceActive; 
    
    // Hilo principal para monitoreo periódico sin bloquear la UI.
    private final Handler persistenceHandler = new Handler(Looper.getMainLooper()); 
    
    // Tiempo entre chequeos (45s es suficiente para Android moderno, pero ajustable).
    private static final long PERSISTENCE_CHECK_MS = 60_000L; 
    private long lastCameraRecoveryAttempt = 0; // Timestamp para evitar reinicios inmediatos de cámara tras fallo.

    public ServerService() { super(); }

    @Override public void onCreate() {
        super.onCreate();
        
        synchronized(this) { serviceActive = true; running = false;} 

        createNotificationChannel(); 
        
        try{ reportCoreState("network", "STARTING"); registerNetworkRecovery(); } catch(Exception e){ Log.e(TAG,"Error inicializando watchdogs",e);}

        startForeground(NOTIFICATION_ID, buildNotification("Inicializando servidor...")); 
        
        persistenceHandler.removeCallbacks(persistenceCheck); 
        persistenceHandler.postDelayed(persistenceCheck, PERSISTENCE_CHECK_MS); // Iniciar chequeo periódico.

        try{ WebServerManager.start(this); } catch(IOException e){ running=false; Log.e(TAG, "No se pudo iniciar WebServer", e);}
        
        if(running) { 
            DeviceRegistryManager.registrarDispositivoEnNube(getApplicationContext(), null); 
            CloudflareTunnelManager.iniciarTunel(this); 
        } else {
             Log.w(TAG, "WebServer falló en inicio inicial, watchdog intentará recuperarlo.");
        }

        PruxAdbEngine.get(this).startPersistentMonitoring(); // Asegurar monitor ADB inmediatamente.
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY; // Mantener servicio si se reinicia tras desconexión de red.
    }

    /** Watchdog principal: Recupera componentes individuales sin reiniciar todo el proceso. */
    private final Runnable persistenceCheck = new Runnable() { 
        @Override public void run() { 
            if(!serviceActive) { persistenceHandler.removeCallbacks(persistenceCheck); return;} 

            try{ verifyAndRecoverComponents(); } catch(Throwable t){ Log.e(TAG,"Watchdog ciclo falló",t);} 
            
            // Pausa dinámica para evitar saturación en Android 8/9 (retraso ligeramente mayor).
            long delay = Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ? 50_000L : PERSISTENCE_CHECK_MS; 
            
             if(delay > 60_000L && !Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) { 
                 // Ajuste específico: si es muy antiguo, chequear cada minuto.
                 persistenceHandler.postDelayed(this, delay); 
             } else { 
                persistenceHandler.postDelayed(this, PERSISTENCE_CHECK_MS); 
            }

        }};

    private void verifyAndRecoverComponents() {
        try{ 
            if(!WebServerManager.isRunning()) { Log.w(TAG,"Watchdog: WebServer detenido; intentando recuperarlo."); WebServerManager.start(getApplicationContext()); running=true;} 

            if(running && !CloudflareTunnelManager.isRequested()){ CloudflareTunnelManager.iniciarTunel(getApplicationContext());} 
            
            PruxAdbEngine.get(getApplicationContext()).startPersistentMonitoring(); // Reiniciar monitor ADB si se desconectó.

             long now = SystemClock.elapsedRealtime(); 
             if(CameraService == null || (CameraService.isInstanceNull())){ 
                 // Evitar reinicio inmediato de cámara tras fallo (dar 120s de espera).
                if(now - lastCameraRecoveryAttempt >= 120_000L){ 
                    lastCameraRecoveryAttempt = now; 
                    Log.w(TAG, "Watchdog: CameraService no activo; solicitando recuperación."); 
                    ContextCompat.startForegroundService(getApplicationContext(), new Intent(this, CameraService.class)); 
                } else {
                     // Si pasó menos tiempo, es un "reboot rápido", esperar.
                     Thread.sleep(500L); // Pequeño respiro para evitar stack overflow en hilos.
                }

            } catch(Throwable error) { Log.w(TAG,"Watchdog: Android no permitió reactivar CameraService inmediatamente",error);} 

        } catch(Exception e){ running=false; Log.e(TAG,"Recuperación crítica falló",e);}

    }

    private Notification buildNotification(String text) { 
        String ip = WebServerManager.get() != null ? ":" + WebServerManager.getPuerto() : "Pendiente de IP"; 
        
        return new NotificationCompat.Builder(this, CHANNEL_ID) 
                .setContentTitle("DetectCamera") 
                .setContentText(text + " · " + ip) 
                .setSmallIcon(android.R.drawable.ic_menu_camera) 
                .setPriority(NotificationCompat.PRIORITY_MIN) // No molestar al usuario (silencioso).
                .setOngoing(true).build(); 

    }

    @Override public void onDestroy() {
        running = false; serviceActive = false; 
        
        persistenceHandler.removeCallbacks(persistenceCheck); 
        reportCoreState("network", "STOPPED"); 
        
        WebServerManager.stop(); CloudflareTunnelManager.detenerTunel(); 
        
        Log.w(TAG, "ServerService destruido correctamente."); 
        super.onDestroy();
    }

    private void registerNetworkRecovery(){ /* Lógica interna para registrar en PRUX CORE. */ }
    
    // Notifica al núcleo sobre cambios de estado (ej: network=RUNNING/ERROR).
    private void reportCoreState(String key, String state) { PruxCore core = PruxCore.get(); if(core!=null) core.reportComponent(key, state, null);}


}
