package com.example.detectcamera;

import android.media.*;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.example.detectcamera.core.PruxCore;
import com.example.detectcamera.core.PruxPrefs;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

public class AudioStreamManager {

    private static final String TAG = "AudioStreamManager";
    private static final int SAMPLE_RATE = 44100;
    private static final int CHANNEL = AudioFormat.CHANNEL_IN_MONO;
    private static final int FORMAT  = AudioFormat.ENCODING_PCM_16BIT;
    private static final int MAX_ERRORES = 5;
    private static final long RETRY_INITIAL = 1000L;
    private static final long RETRY_MAX     = 30000L;
    private static final long STALL_MS      = 3000L;
    private static final int  QUEUE_CAP     = 32;   // ~32 * 20ms = 640ms de colchón

    private static final class Session {
        final int mode;
        final MediaProjection projection;
        final ArrayBlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAP);
        final AudioQueueInputStream input;
        final AtomicLong ultimoByte = new AtomicLong(System.currentTimeMillis());

        volatile boolean running = true;
        volatile AudioRecord recorder;
        volatile Thread thread;
        volatile ScheduledFuture<?> retry;
        volatile ScheduledFuture<?> watchdog;
        volatile int retryCount = 0;

        AcousticEchoCanceler aec;
        NoiseSuppressor ns;
        AutomaticGainControl agc;

        Session(int mode, MediaProjection projection, AudioQueueInputStream input) {
            this.mode = mode;
            this.projection = projection;
            this.input = input;
        }
    }

    private final ScheduledExecutorService exec =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "AudioRecovery");
                t.setDaemon(true);
                return t;
            });

    private volatile Session current;

    public synchronized InputStream iniciarCaptura(int modo, MediaProjection projection) {
        detenerInterno(false);
        if (modo == 0) { PruxPrefs.setAudioMode(0); return null; }
        if (modo != 1 && modo != 2) { PruxPrefs.setAudioMode(0); return null; }
        if (modo == 2 && (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || projection == null)) {
            reportarError("AUDIO_INTERNAL_PROJECTION_REQUIRED");
            PruxPrefs.setAudioMode(0);
            return null;
        }

        AudioQueueInputStream in = new AudioQueueInputStream(QUEUE_CAP);
        Session s = new Session(modo, projection, in);
        current = s;
        PruxPrefs.setAudioMode(modo);

        if (modo == 2 && projection != null) {
            // Si el sistema revoca el token → no reintentar en bucle
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    reportarError("PROJECTION_REVOKED");
                    detenerPorRevocacion(s);
                }
            }, new Handler(Looper.getMainLooper()));
        }

        arrancarAudioRecord(s, true);
        return in;
    }

    private void arrancarAudioRecord(Session s, boolean primerInicio) {
        if (s == null || !s.running || current != s) return;

        AudioRecord rec = null;
        try {
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, FORMAT);
            if (min <= 0) min = 8192;
            int buf = Math.max(min * 4, 8192);

            rec = crearRecord(s, buf);
            if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
                if (rec != null) try { rec.release(); } catch (Exception ignored) {}
                reportarError("AUDIO_INIT_FAILED");
                programarReintento(s);
                return;
            }

            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                try { rec.stop(); } catch (Exception ignored) {}
                try { rec.release(); } catch (Exception ignored) {}
                reportarError("AUDIO_START_FAILED");
                programarReintento(s);
                return;
            }

            if (s.mode == 1) {
                int sid = rec.getAudioSessionId();
                if (AcousticEchoCanceler.isAvailable())  { s.aec = AcousticEchoCanceler.create(sid);  if (s.aec != null) s.aec.setEnabled(true); }
                if (NoiseSuppressor.isAvailable())       { s.ns  = NoiseSuppressor.create(sid);       if (s.ns  != null) s.ns.setEnabled(true);  }
                if (AutomaticGainControl.isAvailable())  { s.agc = AutomaticGainControl.create(sid);  if (s.agc != null) s.agc.setEnabled(true); }
            }

            s.recorder = rec;
            s.retryCount = 0;
            s.ultimoByte.set(System.currentTimeMillis());

            final AudioRecord r = rec;
            final int bsz = buf;
            Thread t = new Thread(() -> bucleCaptura(s, r, bsz), "AudioStreamThread");
            s.thread = t;
            t.start();

            // Watchdog anti-zombi
            s.watchdog = exec.scheduleWithFixedDelay(() -> {
                if (!s.running || current != s) return;
                if (System.currentTimeMillis() - s.ultimoByte.get() > STALL_MS) {
                    Log.w(TAG, "Audio estancado " + STALL_MS + "ms → reiniciando");
                    reportarError("AUDIO_STALLED");
                    // stop() desde otro hilo desbloquea read() colgado
                    try { if (s.recorder != null) s.recorder.stop(); } catch (Exception ignored) {}
                }
            }, 2, 2, TimeUnit.SECONDS);

            Log.i(TAG, "AudioRecord OK, modo=" + s.mode);

        } catch (SecurityException e) {
            if (rec != null) try { rec.release(); } catch (Exception ignored) {}
            reportarError("AUDIO_PERMISSION_DENIED");
            programarReintento(s);
        } catch (Exception e) {
            if (rec != null) try { rec.release(); } catch (Exception ignored) {}
            Log.e(TAG, "Error creando AudioRecord", e);
            reportarError("AUDIO_OPEN_EXCEPTION");
            programarReintento(s);
        }
    }

    private AudioRecord crearRecord(Session s, int buf) {
        if (s.mode == 2) {
            AudioPlaybackCaptureConfiguration cfg =
                    new AudioPlaybackCaptureConfiguration.Builder(s.projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .build();
            AudioFormat fmt = new AudioFormat.Builder()
                    .setEncoding(FORMAT).setSampleRate(SAMPLE_RATE).setChannelMask(CHANNEL).build();
            return new AudioRecord.Builder()
                    .setAudioFormat(fmt).setBufferSizeInBytes(buf)
                    .setAudioPlaybackCaptureConfig(cfg).build();
        }
        return new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, FORMAT, buf);
    }

    private void bucleCaptura(Session s, AudioRecord rec, int bufSize) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);

        final int FRAME = Math.max(bufSize / 4, 2048); // frames de ~10-20 ms
        byte[] scratch = new byte[FRAME];
        int errores = 0;
        boolean recuperar = false;

        try {
            while (s.running && current == s && !Thread.currentThread().isInterrupted()) {
                int n = rec.read(scratch, 0, scratch.length, AudioRecord.READ_BLOCKING);

                if (n > 0) {
                    errores = 0;
                    s.ultimoByte.set(System.currentTimeMillis());

                    byte[] frame = new byte[n];
                    System.arraycopy(scratch, 0, frame, 0, n);

                    // oferta no-bloqueante; si llena, drop-oldest
                    if (!s.queue.offer(frame)) {
                        s.queue.poll();
                        s.queue.offer(frame);
                    }
                } else if (n == 0) {
                    if (++errores >= MAX_ERRORES) { recuperar = true; break; }
                    Thread.sleep(50L);
                } else {
                    if (++errores >= MAX_ERRORES) { recuperar = true; break; }
                    Thread.sleep(200L);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            Log.e(TAG, "Fallo en bucle captura", e);
            reportarError("AUDIO_CAPTURE_LOOP_FAILED");
            recuperar = true;
        } finally {
            liberarRecord(s, rec);
            if (recuperar && s.running && current == s) programarReintento(s);
        }
    }

    private void liberarRecord(Session s, AudioRecord r) {
        if (r == null) return;
        if (s.recorder == r) s.recorder = null;
        try { if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop(); } catch (Exception ignored) {}
        try { r.release(); } catch (Exception ignored) {}
    }

    private synchronized void programarReintento(Session s) {
        if (s == null || !s.running || current != s) return;
        if (s.retry != null && !s.retry.isDone()) return;

        long delay = Math.min(RETRY_INITIAL * (1L << Math.min(s.retryCount, 5)), RETRY_MAX);
        if (s.retryCount > 8) delay = 60_000L; // sondeo lento, no backoff infinito
        s.retryCount++;
        reportarError("AUDIO_RECOVERY_SCHEDULED");

        s.retry = exec.schedule(() -> {
            synchronized (AudioStreamManager.this) {
                s.retry = null;
                if (!s.running || current != s) return;
                if (s.recorder != null
                        && s.recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) return;
                arrancarAudioRecord(s, false);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private synchronized void detenerPorRevocacion(Session s) {
        if (s == null || current != s) return;
        detenerSesion(s);
        current = null;
        PruxPrefs.setAudioMode(0);
    }

    private void detenerSesion(Session s) {
        if (s == null) return;
        s.running = false;

        if (s.retry != null)    { s.retry.cancel(false);    s.retry = null; }
        if (s.watchdog != null) { s.watchdog.cancel(false); s.watchdog = null; }

        Thread t = s.thread;
        if (t != null && t != Thread.currentThread()) t.interrupt();

        AudioRecord r = s.recorder; s.recorder = null;
        if (r != null) {
            try { if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop(); } catch (Exception ignored) {}
            try { r.release(); } catch (Exception ignored) {}
        }
        if (s.aec != null) { s.aec.release(); s.aec = null; }
        if (s.ns  != null) { s.ns.release();  s.ns  = null; }
        if (s.agc != null) { s.agc.release(); s.agc = null; }

        s.input.closeSilently();
    }

    private synchronized void detenerInterno(boolean pref) {
        Session old = current; current = null;
        if (old != null) detenerSesion(old);
        if (pref) PruxPrefs.setAudioMode(0);
    }

    public synchronized void detenerCaptura() { detenerInterno(true); }

    public synchronized boolean isActivo() {
        Session s = current;
        if (s == null || !s.running || s.recorder == null) return false;
        try { return s.recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING; }
        catch (Exception e) { return false; }
    }

    private void reportarError(String ev) {
        PruxCore c = PruxCore.get();
        if (c != null) c.reportComponent("audio", "ERROR", ev, null);
    }

    // ---------- InputStream respaldado por cola: nunca bloquea al productor ----------
    public static final class AudioQueueInputStream extends InputStream {
        private final ArrayBlockingQueue<byte[]> q;
        private byte[] actual;
        private int pos;
        private volatile boolean cerrado;

        AudioQueueInputStream(int cap) { this.q = new ArrayBlockingQueue<>(cap); }

        @Override public int read() throws IOException {
            byte[] b = new byte[1];
            int n = read(b, 0, 1);
            return n <= 0 ? -1 : (b[0] & 0xff);
        }

        @Override public int read(byte[] dst, int off, int len) throws IOException {
            if (cerrado) return -1;
            try {
                while (actual == null || pos >= actual.length) {
                    actual = q.poll(1, TimeUnit.SECONDS);
                    pos = 0;
                    if (actual == null) {
                        if (cerrado) return -1;
                        continue; // timeout: sigue esperando
                    }
                }
                int n = Math.min(len, actual.length - pos);
                System.arraycopy(actual, pos, dst, off, n);
                pos += n;
                return n;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }

        @Override public void close() { cerrado = true; }
        void closeSilently() { cerrado = true; q.clear(); }
    }
}
