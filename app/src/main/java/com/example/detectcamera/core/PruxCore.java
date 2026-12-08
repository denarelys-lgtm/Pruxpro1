package com.example.detectcamera.core;

import android.app.ActivityManager;
import android.content.Context;
import android.util.Log;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class PruxCore {
    private static final String TAG = "PruxCore";
    private static volatile PruxCore instance;

    private final Context appContext;
    private final PruxEventBus eventBus = new PruxEventBus();
    private final PruxModuleRegistry moduleRegistry = new PruxModuleRegistry();
    private final PruxRecoveryManager recoveryManager;
    private final ScheduledThreadPoolExecutor executor;
    private final Map<String, String> states = new HashMap<>();

    private volatile boolean initialized;
    private volatile ScheduledFuture<?> healthTask;
    private volatile ScheduledFuture<?> supervisionTask;

    private PruxCore(Context context) {
        if (context == null) throw new IllegalArgumentException("context null");
        this.appContext = context.getApplicationContext();

        AtomicInteger counter = new AtomicInteger();
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "prux-core-" + counter.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        this.executor = new ScheduledThreadPoolExecutor(2, tf);
        this.executor.setRemoveOnCancelPolicy(true);

        this.recoveryManager = new PruxRecoveryManager(this);
    }

    public static synchronized void initialize(Context context) {
        if (context == null) { Log.w(TAG, "initialize(context=null)"); return; }
        if (instance != null && instance.isInitialized()) {
            Log.d(TAG, "PruxCore ya inicializado");
            return;
        }
        if (instance != null) Log.w(TAG, "Reiniciando instancia existente de PruxCore.");
        try {
            instance = new PruxCore(context);
        } catch (Exception e) {
            Log.e(TAG, "Error al crear instancia", e);
            return;
        }
        instance.start();
    }

    public static PruxCore get() { return instance; }
    public boolean isInitialized() { return initialized; }
    public Context getApplicationContext() { return appContext; }
    public PruxRecoveryManager recovery() { return recoveryManager; }

    private void start() {
        if (initialized) return;
        registerBuiltInModules();
        initialized = true;
        setState("core", "RUNNING");

        healthTask = executor.scheduleWithFixedDelay(this::sampleHealth, 15, 30, TimeUnit.SECONDS);
        supervisionTask = executor.scheduleWithFixedDelay(this::supervise, 20, 20, TimeUnit.SECONDS);

        publish("CORE_READY", "core", singleton("status", "ONLINE"));
        Log.i(TAG, "PRUX CORE inicializado; " +
                moduleRegistry.getDescriptors().size() + " subsistemas registrados.");
    }

    private void registerBuiltInModules() {
        moduleRegistry.registerDescriptor("adb", "ADB Engine",
                "Conexión ADB y Bypasses de Privilegios", "adb");
        moduleRegistry.registerDescriptor("camera", "Camera Engine",
                "Servicio de Cámara persistente", "camera");
        moduleRegistry.registerDescriptor("network", "Network Engine",
                "WebServer HTTP y Túneles Cloudflare", "network");

        for (PruxModuleRegistry.Descriptor d : moduleRegistry.getDescriptors()) {
            setState(d.statusKey, "REGISTERED");
        }
    }

    public void publish(String type, String source, Map<String, String> data) {
        try { eventBus.publish(new PruxEvent(type, source, data)); }
        catch (Exception e) { Log.w(TAG, "Error en bus de eventos", e); }
    }

    public void setState(String key, String value) {
        if (key == null) return;
        synchronized (states) {
            states.put(key, value == null ? "UNKNOWN" : value);
        }
        Map<String, String> data = new HashMap<>();
        data.put("key", key);
        data.put("value", value == null ? "UNKNOWN" : value);
        publish("STATE_CHANGED", "core", data);
    }

    public String getState(String key) {
        synchronized (states) { return states.get(key); }
    }

    public Map<String, String> getStateSnapshot() {
        synchronized (states) { return new HashMap<>(states); }
    }

    public Map<String, String> diagnostics() {
        try {
            Runtime runtime = Runtime.getRuntime();
            long usedHeap = runtime.totalMemory() - runtime.freeMemory();
            return Collections.singletonMap("heapUsed", String.valueOf(usedHeap));
        } catch (Exception e) {
            Log.w(TAG, "Error en diagnóstico", e);
            return singleton("error", "true");
        }
    }

    public void reportComponent(String component, String state, String event) {
        setState(component, state);
        if (event != null) publish(event, component, singleton("state", state));
        if ("ERROR".equalsIgnoreCase(state) || "FAILED".equalsIgnoreCase(state)) {
            recoveryManager.request(component, event == null ? state : event);
        }
    }

    /** Overload de compatibilidad: ServerService llamaba con 4 argumentos (null). */
    public void reportComponent(String component, String state, String event, Object ignored) {
        reportComponent(component, state, event);
    }

    private void supervise() {
        try {
            Map<String, String> snapshot = getStateSnapshot();
            for (Map.Entry<String, String> entry : snapshot.entrySet()) {
                String value = entry.getValue();
                if ("ERROR".equalsIgnoreCase(value) || "FAILED".equalsIgnoreCase(value)) {
                    recoveryManager.request(entry.getKey(), "supervisor-detected-" + value);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Error supervisando subsistemas", error);
        }
        publish("SUPERVISION_CYCLE", "health-monitor",
                singleton("components", String.valueOf(states.size())));
    }

    public int execute(Runnable task) {
        final long id = System.nanoTime();
        executor.execute(() -> {
            try {
                task.run();
                publish("TASK_COMPLETED", "scheduler", singleton("taskId", String.valueOf(id)));
            } catch (Throwable error) {
                Log.e(TAG, "Tarea falló: ", error);
                publish("TASK_FAILED", "scheduler", singleton("taskId", String.valueOf(id)));
            }
        });
        return 0;
    }

    public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
        return executor.schedule(task, delay, unit);
    }

    private void sampleHealth() {
        ActivityManager manager = (ActivityManager) appContext.getSystemService(Context.ACTIVITY_SERVICE);
        try {
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            if (manager != null) manager.getMemoryInfo(memory);

            Runtime runtime = Runtime.getRuntime();
            long usedHeap = runtime.totalMemory() - runtime.freeMemory();

            Map<String, String> data = new HashMap<>();
            data.put("available", String.valueOf(memory.availMem));
            data.put("lowMemory", String.valueOf(memory.lowMemory));
            data.put("appHeapUsedBytes", String.valueOf(usedHeap));

            publish("HEALTH_SAMPLE", "health-monitor", data);

            if (memory.lowMemory) {
                publish("LOW_MEMORY", "health-monitor", singleton("thresholdExceeded", "true"));
                try { Thread.sleep(500L); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        } catch (Throwable error) {
            Log.w(TAG, "Error en sampleHealth", error);
        }
    }

    private static Map<String, String> singleton(String key, String value) {
        Map<String, String> m = new HashMap<>();
        m.put(key, value);
        return m;
    }
}
