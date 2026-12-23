package id.liveswitcher;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.OrientationEventListener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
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
    private long nextAt;
    private byte[] nv21, row;
    private H264Encoder encoder;
    private boolean noH264;
    private long keyAskedAt, previewAt;
    /** Frame terakhir untuk pratinjau di layar HP. */
    volatile byte[] last;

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
        thread.start();
        handler = new Handler(thread.getLooper());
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
            CaptureRequest.Builder req = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            req.addTarget(reader.getSurface());
            req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            device.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    try {
                        if (running) session.setRepeatingRequest(req.build(), null, handler);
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
            if (i == null) return;
            long now = System.currentTimeMillis();
            boolean h264 = sink.h264() && !noH264;
            if (now < nextAt || (!h264 && !sink.videoReady())) return;
            nextAt = now + 1000 / (sink.live() ? sink.quality().fps : Sink.IDLE_FPS) - 8;
            int w = i.getWidth(), h = i.getHeight();
            if (h264) {
                stream(i, w, h);
                if (now < previewAt) return;
                previewAt = now + 500;
            } else if (encoder != null) {
                encoder.close();
                encoder = null;
            }
            toNv21(i, w, h);
            int rot = rotation();
            ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
            out.write(new byte[]{Sink.VIDEO, 0, (byte) rot, 0}, 0, Sink.HEADER);
            new YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), sink.quality().jpeg, out);
            last = out.toByteArray();
            if (!h264) sink.video(last);
        } catch (IllegalStateException e) {
            // pembaca ditutup saat berhenti
        }
    }

    private int rotation() { return (front ? sensor - tiltDegrees + 360 : sensor + tiltDegrees) % 360 / 90; }

    private void stream(Image i, int w, int h) {
        try {
            if (encoder == null) encoder = newEncoder(w, h);
            encoder.encode(i, w, h);
        } catch (IOException | RuntimeException e) {
            noH264 = true; // HP ini tidak sanggup: frame berikutnya kembali JPEG
            if (encoder != null) encoder.close();
            encoder = null;
        }
    }

    private H264Encoder newEncoder(int w, int h) throws IOException {
        H264Encoder.Packer packer = new H264Encoder.Packer();
        H264Encoder[] self = new H264Encoder[1];
        self[0] = new H264Encoder(w, h, sink.quality().fps, sink.quality().bitrate, false, handler, new H264Encoder.Out() {
            @Override public void format(MediaFormat f) { }
            @Override public void frame(ByteBuffer d, MediaCodec.BufferInfo info) {
                byte[] f = packer.pack(d, info, rotation());
                if (f == null || !running || encoder != self[0] || sink.stream(f)) return;
                long now = System.currentTimeMillis();
                if (now - keyAskedAt < 1000) return;
                keyAskedAt = now;
                encoder.requestKeyframe();
            }
            @Override public void failed(Exception e) { noH264 = true; }
        });
        return self[0];
    }

    private void toNv21(Image img, int w, int h) {
        if (nv21 == null) nv21 = new byte[w * h * 3 / 2];
        Image.Plane[] p = img.getPlanes();
        ByteBuffer y = p[0].getBuffer();
        for (int r = 0; r < h; r++) {
            y.position(r * p[0].getRowStride());
            y.get(nv21, r * w, w);
        }
        for (int c = 1; c <= 2; c++) { // NV21 = V lalu U berselang-seling
            ByteBuffer b = p[c].getBuffer();
            int rs = p[c].getRowStride(), ps = p[c].getPixelStride(), len = (w / 2 - 1) * ps + 1;
            if (row == null || row.length < len) row = new byte[len];
            for (int r = 0; r < h / 2; r++) {
                b.position(r * rs);
                b.get(row, 0, len);
                for (int x = 0, o = w * h + r * w + (c == 1 ? 1 : 0); x < len; x += ps, o += 2) nv21[o] = row[x];
            }
        }
    }

    void stop() {
        running = false;
        tilt.disable();
        handler.post(() -> {
            if (encoder != null) encoder.close();
            if (device != null) device.close();
            reader.close();
            thread.quitSafely();
        });
    }
}
