package id.liveswitcher;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

import id.liveswitcher.core.Quality;
import id.liveswitcher.core.Sink;

/** Mengirim gambar YUV (kamera atau video galeri) sebagai JPEG atau H.264, sesuai permintaan server. Dipakai dari satu thread. */
final class FrameSender {
    private static final int PREVIEW_MS = 500;

    private final Sink sink;
    private final Handler handler;
    private final int preferredFps;
    private long nextAt, keyAskedAt, previewAt;
    private byte[] nv21, row;
    private int w, h;
    private volatile int rot;
    private H264Encoder encoder;
    private Quality encoderQuality;
    private volatile boolean noH264;
    private volatile boolean closed;
    /** Frame JPEG terakhir, untuk pratinjau di layar HP. */
    volatile byte[] last;

    /** handler: thread tempat send() dipanggil. */
    FrameSender(Sink sink, Handler handler, int maxFps) {
        this.sink = sink;
        this.handler = handler;
        this.preferredFps = maxFps;
    }

    /** true bila frame berikutnya sudah waktunya; memeriksa dulu menghemat penyalinan. */
    boolean due() {
        return !closed && System.currentTimeMillis() >= nextAt && ((sink.h264() && !noH264) || sink.videoReady());
    }

    void send(Image i, int rotation) {
        if (!due()) return;
        nextAt = System.currentTimeMillis() + 1000 / (sink.live() ? Math.min(preferredFps, sink.quality().fps) : Sink.IDLE_FPS) - 8;
        rot = rotation;
        Rect c = i.getCropRect();
        int step = 1;
        while (Math.max(c.width(), c.height()) / step > Math.max(sink.quality().size, 1280)) step++;
        toNv21(i, c, step);
        dispatch();
    }

    /** Kirim ulang gambar terakhir, misalnya saat video dijeda lalu mode JPEG/H.264 berganti. */
    void resend() { if (nv21 != null && !closed) dispatch(); }

    private void dispatch() {
        boolean h264 = sink.h264() && !noH264;
        if (h264) {
            stream();
            long now = System.currentTimeMillis();
            if (now < previewAt) return;
            previewAt = now + PREVIEW_MS;
        } else {
            dropEncoder();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(128 * 1024);
        out.write(new byte[]{Sink.VIDEO, 0, (byte) rot, 0}, 0, Sink.HEADER);
        new YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), sink.quality().jpeg, out);
        last = out.toByteArray();
        if (!h264) sink.video(last.clone()); // salinan: hub menulis nomor sumber ke header
    }

    private void stream() {
        try {
            if (encoder != null && encoderQuality != sink.quality()) dropEncoder();
            if (encoder == null) encoder = newEncoder();
            encoder.encode(nv21, w, h);
        } catch (IOException | RuntimeException e) {
            noH264 = true; // HP ini tidak sanggup: frame berikutnya kembali JPEG
            dropEncoder();
        }
    }

    private void dropEncoder() {
        if (encoder != null) encoder.close();
        encoder = null;
    }

    private H264Encoder newEncoder() throws IOException {
        encoderQuality = sink.quality();
        H264Encoder.Packer packer = new H264Encoder.Packer();
        H264Encoder[] self = new H264Encoder[1];
        self[0] = new H264Encoder(w, h, encoderQuality.fps, encoderQuality.bitrate, false, handler, new H264Encoder.Out() {
            @Override public void format(MediaFormat f) { }
            @Override public void frame(ByteBuffer d, MediaCodec.BufferInfo info) {
                byte[] f = packer.pack(d, info, rot);
                if (f == null || closed || encoder != self[0] || sink.stream(f)) return;
                long now = System.currentTimeMillis();
                if (now - keyAskedAt < 1000) return;
                keyAskedAt = now;
                encoder.requestKeyframe();
            }
            @Override public void failed(Exception e) { noH264 = true; }
        });
        return self[0];
    }

    /** step 2 berarti setiap piksel kedua, untuk video yang jauh lebih besar dari kualitas yang dipilih. */
    private void toNv21(Image img, Rect c, int step) {
        int nw = c.width() / step & ~1, nh = c.height() / step & ~1;
        if (nw != w || nh != h) {
            w = nw;
            h = nh;
            nv21 = new byte[w * h * 3 / 2];
            dropEncoder();
        }
        Image.Plane[] p = img.getPlanes();
        for (int k = 0; k < 3; k++) { // NV21 = Y, lalu V dan U berselang-seling
            ByteBuffer b = p[k].getBuffer();
            int half = k == 0 ? 1 : 2, pw = w / half, ph = h / half, rs = p[k].getRowStride(), ps = p[k].getPixelStride();
            int left = c.left / half * ps, top = c.top / half, jump = ps * step, len = (pw - 1) * jump + 1;
            if (row == null || row.length < len) row = new byte[len];
            for (int y = 0; y < ph; y++) {
                b.position((top + y * step) * rs + left);
                if (k == 0 && jump == 1) { b.get(nv21, y * w, w); continue; }
                b.get(row, 0, len);
                if (k == 0) for (int x = 0, o = y * w; x < len; x += jump, o++) nv21[o] = row[x];
                else for (int x = 0, o = w * h + y * w + (k == 1 ? 1 : 0); x < len; x += jump, o += 2) nv21[o] = row[x];
            }
        }
    }

    void close() {
        closed = true;
        dropEncoder();
    }
}
