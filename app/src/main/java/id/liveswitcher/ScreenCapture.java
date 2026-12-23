package id.liveswitcher;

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
import android.util.DisplayMetrics;
import android.view.Display;

import java.io.ByteArrayOutputStream;

import id.liveswitcher.core.Sink;

/** Menangkap layar sebagai JPEG, mengikuti rotasi layar. */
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
    }

    /** @return true bila ukuran berubah */
    private boolean measure() {
        DisplayMetrics m = new DisplayMetrics();
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m);
        float k = Math.min(1f, sink.quality().size / (float) Math.max(m.widthPixels, m.heightPixels));
        int nw = Math.round(m.widthPixels * k) & ~1, nh = Math.round(m.heightPixels * k) & ~1;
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
                if (pending != null) pending.close();
                pending = i;
            }
        }, grab);
        return r;
    }

    /** Dipanggil saat layar diputar atau kualitas diganti. */
    void refresh() {
        grab.post(() -> {
            synchronized (lock) {
                if (!running || !measure()) return;
                if (pending != null) { pending.close(); pending = null; }
                ImageReader old = reader;
                reader = newReader();
                display.setSurface(null);
                display.resize(w, h, dpi);
                display.setSurface(reader.getSurface());
                old.close();
            }
        });
    }

    private void encodeLoop() {
        if (!running) return;
        long t = System.currentTimeMillis();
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
            reader.close();
        }
        grabThread.quitSafely();
        encodeThread.quitSafely();
    }

    @Override public void onDisplayChanged(int id) { if (id == Display.DEFAULT_DISPLAY) refresh(); }
    @Override public void onDisplayAdded(int id) { }
    @Override public void onDisplayRemoved(int id) { }
}
