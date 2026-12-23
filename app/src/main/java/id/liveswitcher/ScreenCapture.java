package id.liveswitcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.Display;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

import id.liveswitcher.core.Quality;
import id.liveswitcher.core.Sink;

/** Menangkap layar sebagai JPEG atau H.264, mengikuti rotasi layar. */
final class ScreenCapture implements DisplayManager.DisplayListener {
    private final DisplayManager dm;
    private final Sink sink;
    private final HandlerThread grabThread = new HandlerThread("screen-grab"), encodeThread = new HandlerThread("screen-encode");
    private final Handler grab, encode;
    private final Object lock = new Object();
    private final VirtualDisplay display;
    private ImageReader reader;
    private Image pending;
    private Bitmap bitmap;
    private int w, h, dpi;
    private volatile boolean running = true;
    private volatile H264Encoder encoder;
    /** Kapan mulai menunggu gambar pertama setelah permukaan diganti; 0 = sudah datang. */
    private volatile long waitingSince;
    private volatile boolean noH264;
    private Quality quality;
    private long keyAskedAt;

    ScreenCapture(Context ctx, MediaProjection projection, Sink sink) {
        this.sink = sink;
        dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        grabThread.start();
        encodeThread.start();
        grab = new Handler(grabThread.getLooper());
        encode = new Handler(encodeThread.getLooper());
        measure();
        reader = newReader();
        display = projection.createVirtualDisplay("LiveSwitcher", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, grab);
        dm.registerDisplayListener(this, grab);
        encode.post(this::encodeLoop);
        refresh();
    }

    /** @return true bila ukuran berubah */
    private boolean measure() {
        int align = wantH264() ? ~15 : ~1; // encoder perangkat keras lazimnya minta kelipatan 16
        DisplayMetrics m = new DisplayMetrics();
        Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
        d.getRealMetrics(m);
        // di layanan latar belakang ukuran bisa tetap memakai arah lama, jadi arahnya diambil dari rotasi
        Display.Mode mode = d.getMode();
        boolean turned = (d.getRotation() & 1) == 1;
        boolean wide = (mode.getPhysicalWidth() > mode.getPhysicalHeight()) != turned;
        int sw = wide ? Math.max(m.widthPixels, m.heightPixels) : Math.min(m.widthPixels, m.heightPixels);
        int sh = m.widthPixels + m.heightPixels - sw;
        float k = Math.min(1f, sink.quality().size / (float) Math.max(sw, sh));
        int nw = Math.round(sw * k) & align, nh = Math.round(sh * k) & align;
        if (nw == w && nh == h) return false;
        w = nw;
        h = nh;
        dpi = Math.max(1, Math.round(m.densityDpi * k));
        return true;
    }

    private ImageReader newReader() {
        // 4 = satu sedang dienkode, satu menunggu, dua untuk acquireLatestImage
        ImageReader r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4);
        r.setOnImageAvailableListener(x -> {
            synchronized (lock) {
                if (x != reader || !running) return;
                Image i = x.acquireLatestImage();
                if (i == null) return;
                waitingSince = 0;
                if (pending != null) pending.close();
                pending = i;
            }
        }, grab);
        return r;
    }

    private boolean wantH264() { return sink.h264() && !noH264; }

    /** Dipanggil saat layar diputar, kualitas diganti, atau H.264 dinyalakan/dimatikan. */
    void refresh() {
        grab.post(() -> {
            synchronized (lock) {
                if (!running) return;
                boolean h264 = wantH264(), switched = h264 != (encoder != null), requality = h264 && quality != sink.quality();
                if (!measure() && !switched && !requality) return;
                if (pending != null) { pending.close(); pending = null; }
                H264Encoder oldEncoder = encoder;
                ImageReader old = reader;
                encoder = null;
                if (h264) {
                    try {
                        quality = sink.quality();
                        encoder = newEncoder();
                    } catch (IOException e) {
                        noH264 = true; // HP ini tidak sanggup: tetap kirim JPEG
                        measure();
                    }
                }
                reader = newReader();
                display.setSurface(null);
                display.resize(w, h, dpi);
                display.setSurface(encoder != null ? encoder.surface : reader.getSurface());
                waitingSince = System.currentTimeMillis();
                old.close();
                if (oldEncoder != null) oldEncoder.close();
            }
        });
    }

    /** Ukuran layar yang dilaporkan sistem kadang baru benar sesaat setelah pemberitahuan rotasi. */
    void displayChanged() {
        refresh();
        grab.postDelayed(this::refresh, 300);
        grab.postDelayed(this::refresh, 1200);
    }

    private H264Encoder newEncoder() throws IOException {
        H264Encoder.Packer packer = new H264Encoder.Packer();
        H264Encoder[] self = new H264Encoder[1];
        self[0] = new H264Encoder(w, h, quality.fps, quality.bitrate, true, encode, new H264Encoder.Out() {
            @Override public void format(MediaFormat f) { }
            @Override public void frame(ByteBuffer d, MediaCodec.BufferInfo info) {
                byte[] f = packer.pack(d, info, 0);
                // sisa keluaran encoder lama tidak boleh menimpa JPEG yang sudah mulai terkirim
                if (f == null || !running || encoder != self[0]) return;
                waitingSince = 0;
                if (!sink.stream(f)) askKeyframe();
            }
            @Override public void failed(Exception e) {
                if (encoder != self[0]) return;
                noH264 = true;
                refresh();
            }
        });
        return self[0];
    }

    /** Layar yang diam tidak selalu digambar ke permukaan baru; pasang ulang sampai ada gambar. */
    private void nudge() {
        waitingSince = System.currentTimeMillis();
        grab.post(() -> {
            synchronized (lock) {
                if (!running) return;
                display.setSurface(null);
                display.setSurface(encoder != null ? encoder.surface : reader.getSurface());
            }
        });
    }

    /** Aliran ke server terputus. Layar diam tidak menghasilkan frame, jadi dipaksa menggambar ulang. */
    private void askKeyframe() {
        long now = System.currentTimeMillis();
        if (now - keyAskedAt < 1000) return;
        keyAskedAt = now;
        grab.post(() -> {
            synchronized (lock) {
                if (!running || encoder == null) return;
                encoder.requestKeyframe();
                display.setSurface(null);
                display.setSurface(encoder.surface);
            }
        });
    }

    private void encodeLoop() {
        if (!running) return;
        long t = System.currentTimeMillis();
        if (waitingSince != 0 && t - waitingSince > 700) nudge();
        try {
            if (sink.videoReady()) encodeOne();
        } catch (IllegalStateException e) {
            // pembaca ditutup saat layar berputar: lanjut ke frame berikutnya
        }
        int fps = sink.live() ? sink.quality().fps : Sink.IDLE_FPS;
        encode.postDelayed(this::encodeLoop, Math.max(5, 1000 / fps - (System.currentTimeMillis() - t)));
    }

    private void encodeOne() {
        int cropW, cropH;
        synchronized (lock) { // hanya selama menyalin piksel
            if (pending == null) return;
            Image i = pending;
            pending = null;
            try {
                Image.Plane p = i.getPlanes()[0];
                int stride = p.getRowStride() / p.getPixelStride();
                cropW = i.getWidth();
                cropH = i.getHeight();
                if (bitmap == null || bitmap.getWidth() != stride || bitmap.getHeight() != cropH)
                    bitmap = Bitmap.createBitmap(stride, cropH, Bitmap.Config.ARGB_8888);
                java.nio.ByteBuffer src = p.getBuffer();
                src.rewind();
                int need = bitmap.getByteCount();
                if (src.remaining() < need) { // baris terakhir kadang tanpa padding
                    java.nio.ByteBuffer full = java.nio.ByteBuffer.allocate(need);
                    full.put(src);
                    full.rewind();
                    src = full;
                }
                bitmap.copyPixelsFromBuffer(src);
            } finally {
                i.close();
            }
        }
        Bitmap b = bitmap.getWidth() == cropW ? bitmap : Bitmap.createBitmap(bitmap, 0, 0, cropW, cropH);
        ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
        out.write(new byte[]{Sink.VIDEO, 0, 0, 0}, 0, Sink.HEADER);
        b.compress(Bitmap.CompressFormat.JPEG, sink.quality().jpeg, out);
        if (b != bitmap) b.recycle();
        if (running) sink.video(out.toByteArray());
    }

    void stop() {
        dm.unregisterDisplayListener(this);
        synchronized (lock) {
            running = false;
            if (pending != null) { pending.close(); pending = null; }
            display.release();
            if (encoder != null) encoder.close();
            reader.close();
        }
        grabThread.quitSafely();
        encodeThread.quitSafely();
    }

    @Override public void onDisplayChanged(int id) { if (id == Display.DEFAULT_DISPLAY) displayChanged(); }
    @Override public void onDisplayAdded(int id) { }
    @Override public void onDisplayRemoved(int id) { }
}
