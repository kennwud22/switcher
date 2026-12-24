package id.liveswitcher;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.OrientationEventListener;

import java.util.Collections;

import id.liveswitcher.core.Sink;

/** Kamera sebagai JPEG atau H.264. Rotasi dikirim di header, penonton yang memutar gambarnya. */
final class CameraCapture {
    interface Errors { void cameraFailed(String why); }

    private final Sink sink;
    private final Errors errors;
    private final HandlerThread thread = new HandlerThread("camera");
    private final Handler handler;
    private final OrientationEventListener tilt;
    private final boolean front;
    private final int sensor;
    private final ImageReader reader;
    private CameraDevice device;
    private volatile int tiltDegrees;
    private volatile boolean running = true;
    private final FrameSender sender;
    private final Rect area;
    private final int maxZoom;
    private final boolean hasTorch;
    private volatile int zoom = 100;
    private volatile boolean torch;
    private CaptureRequest.Builder request;
    private CameraCaptureSession session;

    @SuppressLint("MissingPermission") // izin diminta di MainActivity sebelum kamera dipilih
    CameraCapture(Context ctx, boolean front, Sink sink, Errors errors) throws CameraAccessException {
        this.sink = sink;
        this.errors = errors;
        this.front = front;
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        String id = null;
        int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        for (String c : cm.getCameraIdList()) {
            Integer f = cm.getCameraCharacteristics(c).get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == want) { id = c; break; }
        }
        if (id == null) throw new CameraAccessException(CameraAccessException.CAMERA_ERROR, "Kamera ini tidak ada di HP.");
        CameraCharacteristics info = cm.getCameraCharacteristics(id);
        Integer so = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensor = so == null ? 90 : so;
        Size s = pick(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.YUV_420_888), sink.quality().size);
        area = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Float z = info.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        maxZoom = z == null || area == null ? 100 : Math.round(Math.min(10f, z) * 100);
        hasTorch = Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        thread.start();
        handler = new Handler(thread.getLooper());
        sender = new FrameSender(sink, handler, 30);
        reader = ImageReader.newInstance(s.getWidth(), s.getHeight(), ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(this::frame, handler);
        tilt = new OrientationEventListener(ctx) {
            @Override public void onOrientationChanged(int d) {
                if (d == ORIENTATION_UNKNOWN) return;
                // pindah hanya setelah jelas miring, supaya gambar tidak bolak-balik di sekitar 45 derajat
                int diff = Math.abs(d - tiltDegrees);
                if (Math.min(diff, 360 - diff) > 55) tiltDegrees = (d + 45) / 90 * 90 % 360;
            }
        };
        tilt.enable();
        cm.openCamera(id, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice d) {
                if (!running) { d.close(); return; }
                device = d;
                startSession();
            }
            @Override public void onDisconnected(CameraDevice d) { d.close(); fail("Kamera diambil alih aplikasi lain."); }
            @Override public void onError(CameraDevice d, int code) { d.close(); fail("Kamera gagal dibuka (kode " + code + ")."); }
        }, handler);
    }

    private void fail(String why) { if (running) errors.cameraFailed(why); }

    /** Ukuran terbesar yang tidak melebihi target, mengutamakan 16:9. */
    private static Size pick(Size[] all, int target) {
        Size best = null;
        double bestScore = -1;
        for (Size s : all) {
            double score = s.getWidth() > target ? 1.0 / s.getWidth()
                    : s.getWidth() + (Math.abs(s.getWidth() / (double) s.getHeight() - 16 / 9.0) < .05 ? 400 : 0);
            if (score > bestScore) { bestScore = score; best = s; }
        }
        return best;
    }

    @SuppressWarnings("deprecation") // versi penggantinya baru ada di Android 9
    private void startSession() {
        try {
            CaptureRequest.Builder req = request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            req.addTarget(reader.getSurface());
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            device.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    try {
                        if (!running) return;
                        session = s;
                        s.setRepeatingRequest(req.build(), null, handler);
                    } catch (CameraAccessException | IllegalStateException e) {
                        fail("Kamera berhenti: " + e.getMessage());
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession session) { fail("Kamera menolak pengaturan gambar."); }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            fail("Kamera berhenti: " + e.getMessage());
        }
    }

    private void frame(ImageReader r) {
        if (!running) return;
        try (Image i = r.acquireLatestImage()) {
            if (i != null) sender.send(i, rotation());
        } catch (IllegalStateException e) {
            // pembaca ditutup saat berhenti
        }
    }

    private int rotation() { return (front ? sensor - tiltDegrees + 360 : sensor + tiltDegrees) % 360 / 90; }

    byte[] last() { return sender.last; }

    /** Untuk Sink.camera(). */
    String state() { return (front ? "front " : "back ") + zoom + " " + maxZoom + " " + (hasTorch ? 1 : 0) + " " + (torch ? 1 : 0); }

    void zoom(int percent) {
        zoom = Math.max(100, Math.min(maxZoom, percent));
        handler.post(this::apply);
    }

    void torch(boolean on) {
        torch = on && hasTorch;
        handler.post(this::apply);
    }

    private void apply() {
        if (!running || session == null) return;
        try {
            int w = area.width() * 100 / zoom, h = area.height() * 100 / zoom, x = (area.width() - w) / 2, y = (area.height() - h) / 2;
            request.set(CaptureRequest.SCALER_CROP_REGION, new Rect(x, y, x + w, y + h));
            request.set(CaptureRequest.FLASH_MODE, torch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
            session.setRepeatingRequest(request.build(), null, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            fail("Kamera berhenti: " + e.getMessage());
        }
    }

    void stop() {
        running = false;
        tilt.disable();
        handler.post(() -> {
            sender.close();
            if (device != null) device.close();
            reader.close();
            thread.quitSafely();
        });
    }
}
