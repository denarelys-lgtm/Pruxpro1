
package com.example.detectcamera;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

public final class ScreenCaptureController {

    private static final String TAG = "ScreenCapture";
    private static final String DISPLAY_NAME = "Prux-WebServer-Display";

    private static final int MAX_WIDTH = 1280;
    private static final int JPEG_QUALITY = 50;

    private final Context context;
    private final WebServer webServer;
    private final MediaProjection mediaProjection;

    private HandlerThread captureThread;
    private Handler captureHandler;

    private ImageReader imageReader;
    private VirtualDisplay virtualDisplay;

    private MediaProjection.Callback projectionCallback;

    private int width;
    private int height;
    private int densityDpi;

    private volatile boolean released;
    private volatile boolean projectionStopped;

    public ScreenCaptureController(
            Context context,
            MediaProjection mediaProjection,
            WebServer webServer) {

        this.context = context.getApplicationContext();
        this.mediaProjection = mediaProjection;
        this.webServer = webServer;
    }

    public synchronized void start() {

        if (released || projectionStopped ||
                mediaProjection == null ||
                virtualDisplay != null) {
            return;
        }

        try {
            readDisplayMetrics();
            createCaptureThread();
            registerProjectionCallback();
            createImageReader();
            createVirtualDisplay();

        } catch (Throwable t) {
            Log.e(TAG, "Error iniciando captura", t);
            release();
        }
    }

    private void readDisplayMetrics() {

        DisplayMetrics metrics =
                context.getResources().getDisplayMetrics();

        width = Math.max(1, metrics.widthPixels);
        height = Math.max(1, metrics.heightPixels);

        densityDpi = Math.max(1, metrics.densityDpi);

        if (width > MAX_WIDTH) {

            int originalWidth = width;

            width = MAX_WIDTH;

            height = Math.max(
                    1,
                    Math.round(height *
                            (width / (float) originalWidth))
            );
        }
    }

    private void createCaptureThread() {

        captureThread = new HandlerThread("PruxScreenCapture");
        captureThread.start();

        captureHandler =
                new Handler(captureThread.getLooper());
    }

    private void registerProjectionCallback() {

        projectionCallback = new MediaProjection.Callback() {

            @Override
            public void onStop() {

                Log.w(TAG, "MediaProjection detenida");

                projectionStopped = true;

                release();
            }
        };

        mediaProjection.registerCallback(
                projectionCallback,
                captureHandler
        );
    }

    private void createImageReader() {

        imageReader = ImageReader.newInstance(
                width,
                height,
                PixelFormat.RGBA_8888,
                2
        );

        imageReader.setOnImageAvailableListener(
                this::onImageAvailable,
                captureHandler
        );
    }

    private void createVirtualDisplay() {

        int flags =
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR |
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;

        Surface outputSurface = imageReader.getSurface();

        if (outputSurface == null || !outputSurface.isValid()) {
            throw new IllegalStateException(
                    "Surface de captura no válida"
            );
        }

        virtualDisplay = mediaProjection.createVirtualDisplay(
                DISPLAY_NAME,
                width,
                height,
                densityDpi,
                flags,
                outputSurface,
                null,
                captureHandler
        );

        if (virtualDisplay == null) {
            throw new IllegalStateException(
                    "No se pudo crear VirtualDisplay"
            );
        }
    }

    private void onImageAvailable(ImageReader reader) {

        if (released || projectionStopped) {
            return;
        }

        Image image = null;

        Bitmap fullBitmap = null;
        Bitmap cleanBitmap = null;

        try {

            image = reader.acquireLatestImage();

            if (image == null) {
                return;
            }

            if (released || projectionStopped) {
                return;
            }

            Image.Plane[] planes = image.getPlanes();

            if (planes == null || planes.length == 0) {
                return;
            }

            Image.Plane plane = planes[0];

            ByteBuffer buffer = plane.getBuffer();

            if (buffer == null) {
                return;
            }

            int imageWidth = image.getWidth();
            int imageHeight = image.getHeight();

            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();

            if (imageWidth <= 0 ||
                    imageHeight <= 0 ||
                    pixelStride <= 0 ||
                    rowStride <= 0) {
                return;
            }

            long minimumRowBytes =
                    (long) pixelStride * imageWidth;

            if (rowStride < minimumRowBytes) {
                Log.w(TAG, "RowStride inválido");
                return;
            }

            int rowPadding =
                    rowStride - (int) minimumRowBytes;

            int bitmapWidth =
                    imageWidth + rowPadding / pixelStride;

            long requiredBytes =
                    (long) bitmapWidth * imageHeight * 4L;

            if (requiredBytes <= 0 ||
                    requiredBytes > Integer.MAX_VALUE) {
                Log.w(TAG, "Tamaño de imagen inválido");
                return;
            }

            ByteBuffer safeBuffer = buffer.duplicate();

            safeBuffer.rewind();

            if (safeBuffer.remaining() < requiredBytes) {

                Log.w(
                        TAG,
                        "Buffer insuficiente: disponible=" +
                                safeBuffer.remaining() +
                                " requerido=" + requiredBytes
                );

                return;
            }

            safeBuffer.limit((int) requiredBytes);

            if (released || projectionStopped) {
                return;
            }

            fullBitmap = Bitmap.createBitmap(
                    bitmapWidth,
                    imageHeight,
                    Bitmap.Config.ARGB_8888
            );

            fullBitmap.copyPixelsFromBuffer(safeBuffer);

            if (released || projectionStopped) {
                return;
            }

            cleanBitmap = Bitmap.createBitmap(
                    fullBitmap,
                    0,
                    0,
                    imageWidth,
                    imageHeight
            );

            ByteArrayOutputStream baos =
                    new ByteArrayOutputStream(16 * 1024);

            if (cleanBitmap.compress(
                    Bitmap.CompressFormat.JPEG,
                    JPEG_QUALITY,
                    baos)) {

                byte[] jpeg = baos.toByteArray();

                if (jpeg.length > 0 &&
                        webServer != null &&
                        !released &&
                        !projectionStopped) {

                    webServer.actualizarFramePantalla(jpeg);
                }
            }

        } catch (Throwable t) {

            Log.e(TAG, "Error procesando fotograma", t);

        } finally {

            if (image != null) {
                try {
                    image.close();
                } catch (Throwable ignored) {}
            }

            if (cleanBitmap != null) {
                try {
                    cleanBitmap.recycle();
                } catch (Throwable ignored) {}
            }

            if (fullBitmap != null) {
                try {
                    fullBitmap.recycle();
                } catch (Throwable ignored) {}
            }
        }
    }

    public synchronized boolean isRunning() {

        return !released &&
                !projectionStopped &&
                virtualDisplay != null &&
                imageReader != null &&
                captureThread != null &&
                captureThread.isAlive();
    }

    public synchronized void release() {

        if (released) {
            return;
        }

        released = true;

        try {

            if (virtualDisplay != null) {

                virtualDisplay.setSurface(null);
                virtualDisplay.release();

                virtualDisplay = null;
            }

        } catch (Throwable t) {

            Log.w(TAG, "Error liberando VirtualDisplay", t);
        }

        Handler handler = captureHandler;
        HandlerThread thread = captureThread;

        if (handler == null || thread == null) {

            cleanupResources();

            return;
        }

        if (Looper.myLooper() == thread.getLooper()) {

            cleanupResources();

        } else {

            boolean posted = handler.post(this::cleanupResources);

            if (!posted) {
                Log.w(TAG, "Hilo de captura ya no acepta tareas");
            }
        }
    }

    private synchronized void cleanupResources() {

        try {

            if (imageReader != null) {

                imageReader.setOnImageAvailableListener(
                        null,
                        null
                );

                imageReader.close();
                imageReader = null;
            }

        } catch (Throwable t) {

            Log.w(TAG, "Error cerrando ImageReader", t);
        }

        try {

            if (projectionCallback != null &&
                    mediaProjection != null) {

                mediaProjection.unregisterCallback(
                        projectionCallback
                );

                projectionCallback = null;
            }

        } catch (Throwable ignored) {}

        try {

            if (captureThread != null) {

                HandlerThread thread = captureThread;

                captureThread = null;
                captureHandler = null;

                thread.quitSafely();
            }

        } catch (Throwable t) {

            Log.w(TAG, "Error cerrando hilo de captura", t);
        }

        Log.i(TAG, "Recursos de captura liberados");
    }
}
