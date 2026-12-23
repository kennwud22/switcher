package id.liveswitcher;

import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import id.liveswitcher.core.Sink;

/** Encoder H.264 perangkat keras, dengan masukan Surface atau gambar YUV dari kamera. */
final class H264Encoder extends MediaCodec.Callback {
    interface Out {
        void format(MediaFormat f);
        /** Data hanya berlaku selama pemanggilan. */
        void frame(ByteBuffer data, MediaCodec.BufferInfo info);
        void failed(Exception e);
    }

    private static final int KEYFRAME_SECONDS = 2;

    private final MediaCodec codec;
    private final Out out;
    private final Handler handler;
    private final ArrayDeque<Integer> free = new ArrayDeque<>();
    private final int inputSize;
    private byte[] srcRow, dstRow;
    private final CountDownLatch ended = new CountDownLatch(1);
    private boolean closed;
    /** null bila masukannya gambar. */
    final Surface surface;

    /** Semua panggilan ke encode() dan Out terjadi di thread milik handler. */
    H264Encoder(int w, int h, int fps, int bitrate, boolean surfaceInput, Handler handler, Out out) throws IOException {
        this.out = out;
        this.handler = handler;
        inputSize = w * h * 3 / 2;
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, surfaceInput ? MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                : MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEYFRAME_SECONDS);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (surfaceInput) {
            f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100000);
            f.setFloat("max-fps-to-encoder", fps); // layar bisa 120 Hz; encoder cukup menerima secukupnya
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        Surface s = null;
        try {
            codec.setCallback(this, handler);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            if (surfaceInput) s = codec.createInputSurface();
            codec.start();
        } catch (RuntimeException e) {
            codec.release();
            throw new IOException("Encoder H.264 menolak " + w + "x" + h, e);
        }
        surface = s;
    }

    /** Membuat frame siap kirim; konfigurasi SPS/PPS disisipkan di depan setiap keyframe. */
    static final class Packer {
        private byte[] config = new byte[0];

        /** @return null bila data ini hanya konfigurasi */
        byte[] pack(ByteBuffer d, MediaCodec.BufferInfo info, int rot) {
            d.position(info.offset);
            d.limit(info.offset + info.size);
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                config = new byte[info.size];
                d.get(config);
                return null;
            }
            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
            int c = key ? config.length : 0;
            byte[] f = new byte[Sink.STREAM_HEADER + c + info.size];
            f[0] = Sink.STREAM;
            f[2] = (byte) rot;
            f[3] = (byte) (key ? 1 : 0);
            int ms = (int) (info.presentationTimeUs / 1000);
            for (int i = 0; i < 4; i++) f[4 + i] = (byte) (ms >> (24 - 8 * i));
            System.arraycopy(config, 0, f, Sink.STREAM_HEADER, c);
            d.get(f, Sink.STREAM_HEADER + c, info.size);
            return f;
        }
    }

    /** Hanya untuk masukan gambar. Frame dilewati bila encoder masih sibuk. */
    void encode(Image src, int w, int h) {
        Integer i = closed ? null : free.poll();
        if (i == null) return;
        Image dst = codec.getInputImage(i);
        if (dst == null) throw new IllegalStateException("Encoder tidak menerima gambar YUV");
        Image.Plane[] a = src.getPlanes(), b = dst.getPlanes();
        for (int p = 0; p < 3; p++) copy(a[p], b[p], p == 0 ? w : w / 2, p == 0 ? h : h / 2);
        codec.queueInputBuffer(i, 0, inputSize, System.nanoTime() / 1000, 0);
    }

    private void copy(Image.Plane from, Image.Plane to, int w, int h) {
        ByteBuffer a = from.getBuffer(), b = to.getBuffer();
        int as = from.getPixelStride(), bs = to.getPixelStride(), an = (w - 1) * as + 1, bn = (w - 1) * bs + 1;
        if (srcRow == null || srcRow.length < an) srcRow = new byte[an];
        if (dstRow == null || dstRow.length < bn) dstRow = new byte[bn];
        for (int y = 0; y < h; y++) {
            a.position(y * from.getRowStride());
            a.get(srcRow, 0, an);
            int at = y * to.getRowStride();
            b.position(at);
            if (as == 1 && bs == 1) { b.put(srcRow, 0, w); continue; }
            if (bs > 1) { b.get(dstRow, 0, bn); b.position(at); } // jangan menimpa kanal di sela-selanya
            for (int x = 0, i = 0, o = 0; x < w; x++, i += as, o += bs) dstRow[o] = srcRow[i];
            b.put(dstRow, 0, bn);
        }
    }

    void requestKeyframe() {
        handler.post(() -> {
            if (closed) return;
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(b);
        });
    }

    /** Tunggu semua frame yang sudah digambar keluar, paling lama ms. Hanya untuk masukan Surface. */
    void drain(long ms) {
        handler.post(() -> {
            try {
                if (!closed) codec.signalEndOfInputStream();
            } catch (IllegalStateException e) {
                ended.countDown();
            }
        });
        try { ended.await(ms, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
    }

    /** Boleh dipanggil dari thread mana pun. */
    void close() {
        handler.post(() -> {
            if (closed) return;
            closed = true;
            try { codec.stop(); } catch (IllegalStateException ignored) { }
            codec.release();
            if (surface != null) surface.release();
        });
    }

    @Override public void onInputBufferAvailable(MediaCodec c, int i) { if (!closed && surface == null) free.add(i); }

    @Override public void onOutputBufferAvailable(MediaCodec c, int i, MediaCodec.BufferInfo info) {
        if (closed) return;
        try {
            ByteBuffer d = c.getOutputBuffer(i);
            if (d != null && info.size > 0) out.frame(d, info);
            c.releaseOutputBuffer(i, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) ended.countDown();
        } catch (IllegalStateException e) {
            out.failed(e);
        }
    }

    @Override public void onError(MediaCodec c, MediaCodec.CodecException e) { if (!closed) out.failed(e); }
    @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat f) { if (!closed) out.format(f); }
}
