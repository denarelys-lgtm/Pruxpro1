package com.example.detectcamera;

import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.util.Log;

import com.example.detectcamera.core.PruxCore;

import fi.iki.elonen.NanoHTTPD;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

public class WebServer extends NanoHTTPD {

    private byte[] ultimoFramePantalla = null;
    private byte[] ultimoFrameCamara = null;

    private long secuenciaPantalla = 0;
    private long secuenciaCamara = 0;

    private final Object frameLock = new Object();

    private CameraService cameraService;

    private final AudioStreamManager audioStreamManager =
            new AudioStreamManager();

    private int modoCapturaPantalla = 0;
    private Thread threadCapturaShell = null;

    public WebServer(int port) {
        super(port);
    }

    public synchronized void setCameraService(CameraService service) {
        this.cameraService = service;
    }

    public synchronized void clearCameraService(CameraService service) {
        if (this.cameraService == service) {
            this.cameraService = null;
        }
    }

    /** Compatibilidad con llamadas antiguas: HTTP Basic fue eliminado por completo. */
    @Deprecated
    public void setCredenciales(String user, String pass) {
        // Intencionalmente vacío: el servidor ya no almacena ni valida contraseñas.
    }

    public void actualizarFramePantalla(byte[] frame) {
        synchronized (frameLock) {
            this.ultimoFramePantalla = frame;
            secuenciaPantalla++;
            frameLock.notifyAll();
        }
    }

    public void actualizarFrameCamara(byte[] frame) {
        synchronized (frameLock) {
            this.ultimoFrameCamara = frame;
            secuenciaCamara++;
            frameLock.notifyAll();
        }
    }

    public void detenerAudio() {
        audioStreamManager.detenerCaptura();
    }

    // ─────────── NUEVOS helpers de recuperación ───────────

    public boolean isAudioActivo() {
        return audioStreamManager.isActivo();
    }

    public void rearmarAudio(int modo) {
        MediaProjection mp = (cameraService != null)
                ? cameraService.getMediaProjection()
                : null;
        audioStreamManager.iniciarCaptura(modo, mp);
    }

    private CameraService ensureCameraService() {
        CameraService live = CameraService.peekInstance();
        if (live != null) {
            cameraService = live;
            return live;
        }
        return cameraService;
    }

    /**
     * Ejecuta una orden aun si CameraService está siendo creado. La orden viaja
     * en el Intent y se procesa desde onStartCommand, nunca sobre una instancia null.
     */
    private boolean enviarAccionServicio(String action) {
        try {
            CameraService live = ensureCameraService();
            if (live != null) {
                if ("PRUX_WEB_CAMERA_ON".equals(action)) live.iniciarCamara();
                else if ("PRUX_WEB_CAMERA_OFF".equals(action)) live.detenerCamara();
                else if ("PRUX_WEB_CAMERA_TOGGLE".equals(action)) live.alternarCamara();
                else if ("PRUX_WEB_SCREEN_START".equals(action)) cambiarModoPantalla(1);
                else if ("PRUX_WEB_SCREEN_BYPASS".equals(action)) cambiarModoPantalla(2);
                else if ("PRUX_WEB_SCREEN_STOP".equals(action)) cambiarModoPantalla(0);
                return true;
            }
            PruxCore core = PruxCore.get();
            Context ctx = core != null ? core.getApplicationContext() : null;
            if (ctx == null) return false;
            Intent intent = new Intent(ctx, CameraService.class);
            intent.setAction(action);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
            return true;
        } catch (Throwable t) {
            Log.e("WebServer", "No se pudo enviar acción al servicio: " + action, t);
            return false;
        }
    }

    // ─────────── Captura de pantalla ───────────

    public synchronized void cambiarModoPantalla(int nuevoModo) {
        this.modoCapturaPantalla = nuevoModo;

        if (nuevoModo == 2) {
            if (cameraService != null) {
                cameraService.detenerProyeccionPantalla();
            }
            iniciarHiloShell();
        } else if (nuevoModo == 1) {
            detenerHiloShell();
            if (cameraService != null) {
                cameraService.activarCapturaPantalla();
            }
        } else {
            detenerHiloShell();
            if (cameraService != null) {
                cameraService.detenerProyeccionPantalla();
            }
        }
    }

    private void iniciarHiloShell() {
        if (threadCapturaShell != null && threadCapturaShell.isAlive()) {
            return;
        }

        threadCapturaShell = new Thread(() -> {
            while (modoCapturaPantalla == 2
                    && !Thread.currentThread().isInterrupted()) {

                byte[] frameJpeg = ShellScreenCapture.capturarFramePng();

                if (frameJpeg != null) {
                    actualizarFramePantalla(frameJpeg);
                }

                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, "ShellCaptureThread");

        threadCapturaShell.start();
    }

    private void detenerHiloShell() {
        if (threadCapturaShell != null) {
            threadCapturaShell.interrupt();
            threadCapturaShell = null;
        }
    }

    /**
     * En la LAN el panel se abre directamente, sin usuario ni contraseña.
     * En el dominio público Quick Tunnel solo se acepta una sesión emitida
     * después de que PRUX Central autorice un ticket temporal.
     */
    private boolean esHostTunnel(String host) {
        if (host == null) return false;
        String normalized = host.trim().toLowerCase(java.util.Locale.US);
        int colon = normalized.indexOf(':');
        if (colon >= 0) normalized = normalized.substring(0, colon);
        return normalized.endsWith(".trycloudflare.com");
    }

    private boolean tieneCookieValida(IHTTPSession session) {
        String cookieHeader = session.getHeaders().get("cookie");
        if (cookieHeader == null) return false;

        for (String item : cookieHeader.split(";")) {
            String cookie = item.trim();
            if (cookie.startsWith("PRUXSESSION=")) {
                String value = cookie.substring("PRUXSESSION=".length());
                if (DeviceSessionManager.isSessionValid(value)) return true;
            }
        }
        return false;
    }

    private boolean estaAutenticado(IHTTPSession session) {
        String host = session.getHeaders().get("host");

        // Acceso local: abierto, sin HTTP Basic y sin contraseña.
        if (!esHostTunnel(host)) return true;

        // Acceso remoto: obligatorio haber pasado por la autorización de PRUX Central.
        return tieneCookieValida(session);
    }

    /**
     * Canjea un ticket temporal por una cookie persistente.
     * Esta es la única ruta pública del servidor.
     */
    private Response intercambiarTicket(IHTTPSession session) {

        if (session.getMethod() != Method.POST) {
            return newFixedLengthResponse(
                    Response.Status.METHOD_NOT_ALLOWED,
                    "text/plain; charset=utf-8",
                    "Solo se permite POST."
            );
        }

        String origin = session.getHeaders().get("origin");
        String requestHost = session.getHeaders().get("host");
        boolean panelOrigin = "https://detectcameracentral.web.app".equals(origin)
                || "https://detectcameracentral.firebaseapp.com".equals(origin);

        if (!esHostTunnel(requestHost) || !panelOrigin) {
            return newFixedLengthResponse(
                    Response.Status.FORBIDDEN,
                    "text/plain; charset=utf-8",
                    "Origen no autorizado."
            );
        }

        String contentType = session.getHeaders().get("content-type");

        if (contentType == null
                || !contentType.toLowerCase(java.util.Locale.US)
                .startsWith("application/x-www-form-urlencoded")) {

            return newFixedLengthResponse(
                    Response.Status.BAD_REQUEST,
                    "text/plain; charset=utf-8",
                    "Formato de solicitud no válido."
            );
        }

        try {
            Map<String, String> files = new HashMap<>();
            session.parseBody(files);

            String ticket = session.getParms().get("ticket");

            if (ticket == null || ticket.trim().isEmpty()) {
                return newFixedLengthResponse(
                        Response.Status.BAD_REQUEST,
                        "text/plain; charset=utf-8",
                        "Falta el ticket de acceso."
                );
            }

            String cookie = DeviceSessionManager.exchangeTicket(ticket);

            if (cookie == null) {
                return newFixedLengthResponse(
                        Response.Status.UNAUTHORIZED,
                        "text/plain; charset=utf-8",
                        "Ticket inválido, expirado o ya utilizado."
                );
            }

            String html =
                    "<!doctype html><html lang='es'><head>"
                    + "<meta charset='utf-8'>"
                    + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                    + "<title>PRUX conectado</title>"
                    + "</head><body>"
                    + "<p>Acceso autorizado. Abriendo panel PRUX...</p>"
                    + "<script>location.replace('/');</script>"
                    + "</body></html>";

            Response response = newFixedLengthResponse(
                    Response.Status.OK,
                    "text/html; charset=utf-8",
                    html
            );

            response.addHeader(
                    "Set-Cookie",
                    "PRUXSESSION=" + cookie
                            + "; Path=/"
                            + "; Max-Age=315360000"
                            + "; Secure"
                            + "; HttpOnly"
                            + "; SameSite=Lax"
            );

            response.addHeader("Cache-Control", "no-store, no-cache, must-revalidate");
            response.addHeader("Pragma", "no-cache");
            response.addHeader("Referrer-Policy", "no-referrer");
            response.addHeader("X-Content-Type-Options", "nosniff");

            return response;

        } catch (Exception error) {
            Log.e("WebServer", "Error intercambiando ticket.", error);
            return newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    "text/plain; charset=utf-8",
                    "No se pudo completar la autenticación."
            );
        }
    }

    private InputStream crearMJPEGStream(final boolean esCamara) {

        return new InputStream() {

            private ByteArrayInputStream currentFrameStream;
            private long ultimaSecuencia = -1L;
            private volatile boolean cerrado = false;

            @Override
            public int read() throws IOException {
                if (cerrado) return -1;

                if (currentFrameStream == null || currentFrameStream.available() == 0) {
                    if (!cargarSiguienteFrame()) return -1;
                }

                return currentFrameStream.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (cerrado) return -1;
                if (b == null) throw new NullPointerException("b");
                if (off < 0 || len < 0 || len > b.length - off) throw new IndexOutOfBoundsException();
                if (len == 0) return 0;

                if (currentFrameStream == null || currentFrameStream.available() == 0) {
                    if (!cargarSiguienteFrame()) return -1;
                }

                return currentFrameStream.read(b, off, len);
            }

            private boolean cargarSiguienteFrame() {
                synchronized (frameLock) {
                    while (!cerrado) {
                        byte[] frame = esCamara ? ultimoFrameCamara : ultimoFramePantalla;
                        long secuencia = esCamara ? secuenciaCamara : secuenciaPantalla;

                        if (frame != null && frame.length > 0 && secuencia != ultimaSecuencia) {
                            ultimaSecuencia = secuencia;

                            String header =
                                    "--frame\r\n"
                                    + "Content-Type: image/jpeg\r\n"
                                    + "Content-Length: " + frame.length + "\r\n"
                                    + "Cache-Control: no-cache, no-store\r\n\r\n";

                            ByteArrayOutputStream baos =
                                    new ByteArrayOutputStream(header.length() + frame.length + 2);

                            try {
                                baos.write(header.getBytes(StandardCharsets.US_ASCII));
                                baos.write(frame);
                                baos.write('\r');
                                baos.write('\n');
                            } catch (IOException e) {
                                return false;
                            }

                            currentFrameStream = new ByteArrayInputStream(baos.toByteArray());
                            return true;
                        }

                        try {
                            frameLock.wait(2000L);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }

                    return false;
                }
            }

            @Override
            public void close() throws IOException {
                cerrado = true;
                synchronized (frameLock) { frameLock.notifyAll(); }
                super.close();
            }
        };
    }

    @Override
    public Response serve(IHTTPSession session) {

        String uri = session.getUri();

        // Única excepción al filtro global: canje de ticket temporal.
        if ("/auth/exchange".equals(uri)) {
            return intercambiarTicket(session);
        }

        // Todas las demás rutas siguen protegidas.
        if (!estaAutenticado(session)) {
            Response response = newFixedLengthResponse(
                    Response.Status.UNAUTHORIZED,
                    "text/plain; charset=utf-8",
                    "Acceso remoto no autorizado. Abre este dispositivo desde PRUX Central."
            );
            response.addHeader("Cache-Control", "no-store");
            response.addHeader("Referrer-Policy", "no-referrer");
            return response;
        }

        if ("/screen_stream".equals(uri)) {
            Response response = newChunkedResponse(
                    Response.Status.OK,
                    "multipart/x-mixed-replace; boundary=frame",
                    crearMJPEGStream(false)
            );
            response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
            response.addHeader("Connection", "keep-alive");
            return response;
        }

        if ("/camera_stream".equals(uri)) {
            Response response = newChunkedResponse(
                    Response.Status.OK,
                    "multipart/x-mixed-replace; boundary=frame",
                    crearMJPEGStream(true)
            );
            response.addHeader("Cache-Control", "no-cache, no-store, must-revalidate");
            response.addHeader("Connection", "keep-alive");
            return response;
        }

        if ("/audio.wav".equals(uri)) {
            String modeParam = session.getParms().get("mode");
            int modo = 1;
            if ("2".equals(modeParam)) modo = 2;

            PruxCore audioCore = PruxCore.get();
            Context audioContext = audioCore != null ? audioCore.getApplicationContext() : null;
            if (modo == 1 && audioContext != null
                    && androidx.core.content.ContextCompat.checkSelfPermission(
                    audioContext, android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return newFixedLengthResponse(
                        Response.Status.FORBIDDEN,
                        "application/json; charset=utf-8",
                        "{\"status\":\"microphone_permission_required\",\"message\":\"Concede el permiso de micrófono a PRUXPRO desde Android.\"}");
            }

            CameraService activeService = ensureCameraService();
            MediaProjection projection = activeService != null
                    ? activeService.getMediaProjection()
                    : null;

            if (modo == 2 && projection == null) {
                return newFixedLengthResponse(
                        Response.Status.CONFLICT,
                        "application/json; charset=utf-8",
                        "{\"status\":\"projection_required\",\"message\":\"Primero inicia la transmisión de pantalla y acepta el permiso de captura en el teléfono.\"}");
            }
            InputStream audioStream = audioStreamManager.iniciarCaptura(modo, projection);

            if (audioStream != null) {
                return newChunkedResponse(
                        Response.Status.OK,
                        "application/octet-stream",
                        audioStream
                );
            }

            return newFixedLengthResponse(
                    Response.Status.INTERNAL_ERROR,
                    "text/plain",
                    "Error de audio"
            );
        }

        if ("/api/camera".equals(uri)) {
            String action = session.getParms().get("action");
            String serviceAction;
            if ("on".equals(action)) serviceAction = "PRUX_WEB_CAMERA_ON";
            else if ("off".equals(action)) serviceAction = "PRUX_WEB_CAMERA_OFF";
            else if ("toggle".equals(action)) serviceAction = "PRUX_WEB_CAMERA_TOGGLE";
            else return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", "{\"status\":\"invalid_action\"}");
            boolean accepted = enviarAccionServicio(serviceAction);
            return newFixedLengthResponse(
                    accepted ? Response.Status.OK : Response.Status.SERVICE_UNAVAILABLE,
                    "application/json",
                    accepted ? "{\"status\":\"accepted\"}" : "{\"status\":\"service_unavailable\"}");
        }

        if ("/api/screen".equals(uri)) {
            String action = session.getParms().get("action");
            String serviceAction;
            if ("start".equals(action)) serviceAction = "PRUX_WEB_SCREEN_START";
            else if ("bypass".equals(action)) serviceAction = "PRUX_WEB_SCREEN_BYPASS";
            else if ("stop".equals(action)) serviceAction = "PRUX_WEB_SCREEN_STOP";
            else return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", "{\"status\":\"invalid_action\"}");
            boolean accepted = enviarAccionServicio(serviceAction);
            return newFixedLengthResponse(
                    accepted ? Response.Status.OK : Response.Status.SERVICE_UNAVAILABLE,
                    "application/json",
                    accepted ? "{\"status\":\"accepted\",\"note\":\"Si Android pide permiso, confirma la captura en el teléfono.\"}" : "{\"status\":\"service_unavailable\"}");
        }

        String html = "<!DOCTYPE html>"
                + "<html>"
                + "<head>"
                + "<title>Panel de Monitoreo</title>"
                + "<meta name='viewport' content='width=device-width, initial-scale=1.0'>"
                + "<style>"
                + "body { background-color: #121212; color: #ffffff; font-family: Arial, sans-serif; text-align: center; margin: 0; padding: 15px; }"
                + "h1 { color: #00E676; margin-bottom: 15px; font-size: 22px; }"
                + ".container { display: flex; flex-wrap: wrap; justify-content: center; gap: 15px; }"
                + ".card { background: #1e1e1e; padding: 12px; border-radius: 10px; border: 1px solid #333; "
                + "        resize: both; overflow: auto; min-width: 280px; min-height: 250px; width: 440px; height: 350px; "
                + "        display: flex; flex-direction: column; justify-content: space-between; box-shadow: 0 4px 10px rgba(0,0,0,0.5); }"
                + ".card-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px; }"
                + ".card-header h3 { margin: 0; font-size: 15px; color: #00E676; }"
                + ".video-wrapper { flex: 1; display: flex; align-items: center; justify-content: center; background: #000; "
                + "                 overflow: hidden; border-radius: 6px; position: relative; width: 100%; height: 100%; }"
                + "img.stream { max-width: 100%; max-height: 100%; object-fit: contain; transition: transform 0.2s ease; }"
                + "button { padding: 8px 10px; margin: 2px; border: none; border-radius: 5px; font-weight: bold; cursor: pointer; color: white; font-size: 12px; }"
                + ".btn-on { background-color: #00E676; color: #000; }"
                + ".btn-bypass { background-color: #FF9100; color: #000; }"
                + ".btn-off { background-color: #FF1744; }"
                + ".btn-toggle { background-color: #29B6F6; color: #000; }"
                + ".btn-tool { background-color: #424242; color: #fff; }"
                + ".btn-audio { background-color: #AA00FF; color: #fff; width: 100%; padding: 10px; font-size: 13px; font-weight: bold; cursor: pointer; border: none; border-radius: 5px; }"
                + "</style>"
                + "</head>"
                + "<body>"
                + "<h1>Panel de Control de Monitoreo</h1>"
                + "<div class='container'>"

                + "<div class='card' id='cardScreen'>"
                + "  <div class='card-header'>"
                + "    <h3>Transmisión de Pantalla</h3>"
                + "    <div>"
                + "      <button class='btn-tool' onclick=\"rotarImagen('screenImg')\">🔄 90°</button>"
                + "      <button class='btn-tool' onclick=\"pantallaCompleta('cardScreen')\">⛶ Max</button>"
                + "    </div>"
                + "  </div>"
                + "  <div class='video-wrapper'>"
                + "    <img id='screenImg' class='stream' src='/screen_stream' alt='Esperando...'>"
                + "  </div>"
                + "  <div style='margin-top: 8px; display: flex; justify-content: center; gap: 4px;'>"
                + "    <button class='btn-on' onclick=\"comando('/api/screen?action=start')\">Modo Normal</button>"
                + "    <button class='btn-bypass' onclick=\"comando('/api/screen?action=bypass')\">⚡ Bypass Secure</button>"
                + "    <button class='btn-off' onclick=\"comando('/api/screen?action=stop')\">Detener</button>"
                + "  </div>"
                + "</div>"

                + "<div class='card' id='cardCamera'>"
                + "  <div class='card-header'>"
                + "    <h3>Cámara en Vivo</h3>"
                + "    <div>"
                + "      <button class='btn-tool' onclick=\"rotarImagen('cameraImg')\">🔄 90°</button>"
                + "      <button class='btn-tool' onclick=\"pantallaCompleta('cardCamera')\">⛶ Max</button>"
                + "    </div>"
                + "  </div>"
                + "  <div class='video-wrapper'>"
                + "    <img id='cameraImg' class='stream' src='/camera_stream' alt='Apagada'>"
                + "  </div>"
                + "  <div style='margin-top: 8px;'>"
                + "    <button class='btn-on' onclick=\"comando('/api/camera?action=on')\">Encender</button>"
                + "    <button class='btn-off' onclick=\"comando('/api/camera?action=off')\">Apagar</button>"
                + "    <button class='btn-toggle' onclick=\"comando('/api/camera?action=toggle')\">Cambiar</button>"
                + "  </div>"
                + "</div>"

                + "<div class='card' style='height: auto; min-height: 200px;'>"
                + "  <div class='card-header'>"
                + "    <h3>Monitoreo de Audio</h3>"
                + "  </div>"
                + "  <p style='font-size: 12px; color: #ccc; margin: 5px 0;'>Selecciona la fuente de sonido a escuchar:</p>"
                + "  <div style='display: flex; flex-direction: column; gap: 8px; margin-top: 8px;'>"
                + "    <button id='btnMic' class='btn-audio' style='background-color: #AA00FF;' onclick='toggleAudio(1)'>🎙️ Escuchar Micrófono Ambiental</button>"
                + "    <button id='btnInternal' class='btn-audio' style='background-color: #29B6F6; color: #000;' onclick='toggleAudio(2)'>🔊 Escuchar Audio Interno (Llamadas / Apps)</button>"
                + "  </div>"
                + "</div>"

                + "</div>"

                + "<script>"
                + "  var rotaciones = { 'screenImg': 0, 'cameraImg': 0 };"
                + "  var listeningMode = 0;"
                + "  var audioCtx = null;"
                + "  var controller = null;"

                + "  function rotarImagen(id) {"
                + "    rotaciones[id] = (rotaciones[id] + 90) % 360;"
                + "    document.getElementById(id).style.transform = 'rotate(' + rotaciones[id] + 'deg)';"
                + "  }"

                + "  function pantallaCompleta(cardId) {"
                + "    var elem = document.getElementById(cardId);"
                + "    if (!document.fullscreenElement) {"
                + "      if (elem.requestFullscreen) elem.requestFullscreen();"
                + "    } else {"
                + "      if (document.exitFullscreen) document.exitFullscreen();"
                + "    }"
                + "  }"
                + "  async function comando(url) {"
                + "    try { const r = await fetch(url, { cache: 'no-store' }); const t = await r.text();"
                + "      if (!r.ok) throw new Error('HTTP ' + r.status + ' ' + t);"
                + "      if (t.indexOf('projection_required') >= 0) throw new Error('Autoriza primero la captura de pantalla en el teléfono.');"
                + "      return t;"
                + "    } catch (e) { console.error(e); alert('PRUX: ' + e.message); }"
                + "  }"

                + "  async function toggleAudio(modoDeseado) {"
                + "    if (listeningMode === modoDeseado) {"
                + "      detenerAudioWeb();"
                + "      return;"
                + "    }"
                + "    detenerAudioWeb();"

                + "    listeningMode = modoDeseado;"
                + "    audioCtx = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: 44100 });"
                + "    try { await audioCtx.resume(); } catch (e) {}"
                + "    controller = new AbortController();"

                + "    var btnMic = document.getElementById('btnMic');"
                + "    var btnInternal = document.getElementById('btnInternal');"

                + "    if (modoDeseado === 1) {"
                + "      btnMic.innerText = '⏹ Detener Micrófono';"
                + "      btnMic.style.backgroundColor = '#FF1744';"
                + "    } else {"
                + "      btnInternal.innerText = '⏹ Detener Audio Interno';"
                + "      btnInternal.style.backgroundColor = '#FF1744';"
                + "      btnInternal.style.color = '#fff';"
                + "    }"

                + "    try {"
                + "      const response = await fetch('/audio.wav?mode=' + modoDeseado + '&t=' + Date.now(), { signal: controller.signal });"
                + "      if (!response.ok) { const detail = await response.text(); throw new Error('HTTP ' + response.status + ': ' + detail); }"
                + "      const reader = response.body.getReader();"
                + "      let nextTime = 0;"
                + "      let pendingByte = null;"

                + "      while (listeningMode !== 0) {"
                + "        const { done, value } = await reader.read();"
                + "        if (done) break;"

                + "        let rawBytes = value; // AudioStreamManager entrega PCM16 crudo, sin cabecera WAV."
                + "        if (pendingByte !== null) {"
                + "          const joined = new Uint8Array(rawBytes.length + 1); joined[0] = pendingByte; joined.set(rawBytes, 1); rawBytes = joined; pendingByte = null;"
                + "        }"
                + "        if ((rawBytes.byteLength & 1) !== 0) { pendingByte = rawBytes[rawBytes.byteLength - 1]; rawBytes = rawBytes.subarray(0, rawBytes.byteLength - 1); }"
                + "        let pcm16 = new Int16Array(rawBytes.buffer, rawBytes.byteOffset, Math.floor(rawBytes.byteLength / 2));"
                + "        if (pcm16.length === 0) continue;"

                + "        let float32 = new Float32Array(pcm16.length);"
                + "        for (let i = 0; i < pcm16.length; i++) {"
                + "          float32[i] = pcm16[i] / 32768.0;"
                + "        }"

                + "        let audioBuffer = audioCtx.createBuffer(1, float32.length, 44100);"
                + "        audioBuffer.getChannelData(0).set(float32);"

                + "        let source = audioCtx.createBufferSource();"
                + "        source.buffer = audioBuffer;"
                + "        source.connect(audioCtx.destination);"

                + "        let currentTime = audioCtx.currentTime;"
                + "        if (nextTime < currentTime) nextTime = currentTime;"
                + "        source.start(nextTime);"
                + "        nextTime += audioBuffer.duration;"
                + "      }"
                + "    } catch (err) {"
                + "      if (err.name !== 'AbortError') console.error('Audio error:', err);"
                + "    }"
                + "  }"

                + "  function detenerAudioWeb() {"
                + "    listeningMode = 0;"
                + "    if (controller) controller.abort();"
                + "    if (audioCtx) audioCtx.close();"

                + "    var btnMic = document.getElementById('btnMic');"
                + "    var btnInternal = document.getElementById('btnInternal');"

                + "    btnMic.innerText = '🎙️ Escuchar Micrófono Ambiental';"
                + "    btnMic.style.backgroundColor = '#AA00FF';"

                + "    btnInternal.innerText = '🔊 Escuchar Audio Interno (Llamadas / Apps)';"
                + "    btnInternal.style.backgroundColor = '#29B6F6';"
                + "    btnInternal.style.color = '#000';"
                + "  }"
                + "</script>"
                + "</body>"
                + "</html>";

        return newFixedLengthResponse(
                Response.Status.OK,
                "text/html",
                html
        );
    }
}
