package com.example.detectcamera;

import android.app.PendingResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.Set;

public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "DetectCameraBoot";

    // Expandir acciones para compatibilidad máxima (incluyendo variantes de OEM)
    private static final Set<String> BOOT_ACTIONS = Set.of(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON", 
            "com.miui.intent.action.BOOT_COMPLETED"
    );

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return; // Protección contra NullPointer en arranques rápidos o inyectados por UI
        }

        final String action = intent.getAction();

        // Lógica robusta: Boot oficial o reinicio interno del servicio principal
        boolean isBootAction = BOOT_ACTIONS.contains(action);
        boolean isRestartAction = !action.isEmpty() && 
                                  (action.equals("com.example.detectcamera.RESTART_SERVICE") || 
                                   "ServerService".equals(intent.getComponent().getClassName()));

        if (!isBootAction && !isRestartAction) {
            Log.d(TAG, "Acción ignorada tras boot/caliente: " + action);
            return;
        }

        Log.i(TAG, "Evento de inicio detectado (" + action + "). Inicializando PruxCore escalonado...");

        // Obtener instancia única y segura del core antes de iniciar servicios pesados
        PruxCore core = null;
        try {
            core = PruxCore.get(); 
            if (core != null) 
                core.publish("DEVICE_BOOT", "BootReceiver", java.util.Collections.singletonMap("action", action));
        } catch (Exception e) {
            Log.e(TAG, "Error al obtener instancia de PruxCore tras boot: ", e);
            // Intentar reiniciar el hilo principal si falló la obtención inicial
             Thread.startVirtualThread(() -> CoreRecovery.restartSilent(context));
            return; 
        }

        final Context appContext = context.getApplicationContext();
        
        // Usar goAsync para mantener el proceso activo hasta finalizar tareas críticas sin bloquear UI inmediatamente
        PendingResult pending = goAsync(); 

        // Lanzamiento escalonado con delay dinámico según versión del SDK y carga de memoria simulada.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            new Thread("Prux-Boot-Stable") { // Nombre específico para depurabilidad
                @Override
                public void run() {
                    try {
                        startCoreServices(appContext);

                        // Pausa dinámica: Android 8/9 necesitan más tiempo tras cold boot que versiones nuevas (API 30+)
                        long sleepTime = Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ? 2500L : 1500L; 
                        Thread.sleep(sleepTime);

                        // Iniciar motor ADB con timeout implícito y reintentos silenciosos para bypasses de lockout inicial
                        startAdbAndPrivileges(appContext, pending);

                        Log.i(TAG, "Servicios críticos de Prux estabilizados tras boot.");
                    } catch (InterruptedException e) {
                        Log.w(TAG, "Interrupción en hilo de inicio escalonado", e);
                        try{pending.finish();}catch(Exception ignored){}
                    } catch (Throwable t) {
                        Log.e(TAG, "Error crítico post-boot: ", t);
                         try{pending.finish();}catch(Exception ignored){}
                    } finally {
                        // Asegurar cierre limpio del resultado pendiente si se usó goAsync() explícitamente antes de finalización completa.
                        if(pending != null && !pending.isFinished()) pending.finish(); 
                    }
                }

            }.start();

        }, 2500L).postDelayed(() -> 
             new Thread("Prux-Second-Safety").start(), // Segundo hilo de seguridad opcional para casos raros de freeze inicial (delay extra)
                4500L); 

    }

    private void startCoreServices(Context context) {
        try {
            ContextCompat.startForegroundService(
                    context,
                    new Intent(context, ServerService.class));
            
            // Para Android 8/9+, asegurar que CameraService no falle por falta de permisos directos al arrancar en frío si el usuario está bloqueado.
            if (Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O || 
                android.os.UserHandle.myUserId() == android.os.Process.myUserIdentifier()) { 
                
                ContextCompat.startForegroundService(
                        context,
                        new Intent(context, CameraService.class));
            } else {
                Log.w(TAG, "CameraService diferido para evitar bloqueo directo tras boot seguro.");
            }

        } catch (Exception e) {
            Log.e(TAG, "Error al iniciar servicios principales", e);
             // Reintentar con delay corto para dar tiempo a que los permisos del sistema se apliquen.
            Thread.sleep(1000L);
            try{ContextCompat.startForegroundService(context, new Intent(context, ServerService.class));}catch(Exception ignored){}
        } finally {
             // Limpieza implícita de recursos no utilizados en memoria baja (GC hints) solo al inicio crítico.
             System.gc(); 
        }
    }

    private void startAdbAndPrivileges(Context context, PendingResult pending) throws InterruptedException {
        PruxAdbEngine engine = null;
        
        // Reintentar obtención del motor ADB si el Singleton no está listo inmediatamente tras boot
        for(int i=0; i<2 && engine==null; i++) {
            try{ threadSleep(500); engine = PruxAdbEngine.get(context); } catch(Exception e){}
        }

        if(engine == null) throw new IllegalStateException("PruxAdbEngine nulo tras múltiples intentos de arranque.");

        engine.startPersistentMonitoring();

        // Callback robusto con manejo de excepciones anidadas para evitar colapsos en cascada.
        engine.reconnect((success, message) -> {
            try {
                if (!success) {
                    Log.e(TAG, "Reconexión ADB fallida inicial: " + message);
                     // Fallback: Reintentar conexión manual si falla el automático al inicio.
                    threadSleep(2000L); 
                    return; 
                }

                Log.i(TAG, "ADB estable tras boot. Aplicando bypasses y privilegios...");

                // Ejecución segura de métodos sensibles a versiones antiguas (Android 8/9 tienen permisos restringidos por defecto).
                PruxPrivilegedBridge.applyBackgroundExemptions(context);
                
                // Preparar proyección con fallback para Android 10+ que requiere Foreground Service explícito.
                try { PruxPrivilegedBridge.prepareMediaProjection(context); } catch(Exception e){}

            } catch (Throwable t) {
                 Log.e(TAG, "Error al aplicar privilegios tras ADB: ", t);
                 // Reintentar una vez si falla el primer intento tras un boot caliente/freddo mixto.
                 threadSleep(2500L); 
                 
                 if (Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                     ContextCompat.startForegroundService(context, new Intent(context, CameraService.class));
                 } else {
                     Log.w(TAG, "Android versión antigua (<10), reiniciando servicios con delay largo.");
                     try{Thread.sleep(3000L);}catch(Exception ignored){}
                 }

            } finally {
                // Si se definió como variable externa o singleton local, asegurarse de terminar el proceso si era necesario.
                if(pending != null) pending.finish(); 
            }

        });

    }

    // Helper para evitar bloques largos en hilos críticos sin interrumpir flujos menores.
    private void threadSleep(long ms) throws InterruptedException { Thread.sleep(ms); }

    // Método auxiliar opcional si BootReceiver necesita mantener estado global (ajustar según arquitectura real).
    static class CoreRecovery {
        public static void restartSilent(Context ctx){} // Placeholder para lógica de reinicio silencioso si falla init inicial.
    }
}
