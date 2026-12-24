package id.liveswitcher;

import android.graphics.Canvas;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import id.liveswitcher.core.Hub;
import id.liveswitcher.core.Quality;
import id.liveswitcher.core.Sink;

/** Menggambar tayangan akhir dan mengencodenya sekali untuk semua tujuan: file rekaman dan siaran internet. */
final class ProgramEncoder implements Hub.AudioTap, H264Encoder.Out {
    /** Semua panggilan berurutan, tidak pernah bersamaan. */
    interface Output {
        void formats(ProgramEncoder e, MediaFormat video, MediaFormat audio);
        /** Frame pertama selalu keyframe video. d siap dibaca dan boleh disimpan. */
        void sample(boolean video, ByteBuffer d, MediaCodec.BufferInfo info);
        void failed(String why);
    }

    private static final class Slot {
        final Output out;
        boolean ready, flowing;
        Slot(Output o) { out = o; }
    }

    static final int AUDIO_BITRATE = 96000;

    final int w, h, fps, bitrate;
    private final Hub hub;
    private final HandlerThread drawThread = new HandlerThread("pgm-draw"), encodeThread = new HandlerThread("pgm-encode");
    private final Handler draw;
    private final H264Encoder video;
    private final MediaCodec audio;
    private final Thread audioThread;
    private final ArrayBlockingQueue<byte[]> sound = new ArrayBlockingQueue<>(100);
    private final ProgramPainter painter = new ProgramPainter();
    private final List<Slot> outputs = new ArrayList<>();
    private MediaFormat videoFormat, audioFormat;
    private volatile boolean running = true;
    private volatile String failure;

    ProgramEncoder(Hub hub, Quality q, boolean portrait) throws IOException {
        this.hub = hub;
        int a = q == Quality.high ? 1920 : q == Quality.mid ? 1280 : 848, b = q == Quality.high ? 1080 : q == Quality.mid ? 720 : 480;
        w = portrait ? b : a;
        h = portrait ? a : b;
        fps = Math.max(20, q.fps);
        bitrate = q == Quality.high ? 6000000 : q == Quality.mid ? 3500000 : 1500000;
        drawThread.start();
        encodeThread.start();
        draw = new Handler(drawThread.getLooper());
        MediaCodec au = null;
        H264Encoder ve = null;
        try {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, Sink.SAMPLE_RATE, 1);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            au = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            au.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            ve = new H264Encoder(w, h, fps, bitrate, true, new Handler(encodeThread.getLooper()), this);
            au.start();
        } catch (IOException | RuntimeException e) {
            if (ve != null) ve.close();
            if (au != null) au.release();
            drawThread.quitSafely();
            encodeThread.quitSafely();
            throw new IOException("HP ini tidak sanggup mengolah tayangan: " + e.getMessage(), e);
        }
        audio = au;
        video = ve;
        audioThread = new Thread(this::audioLoop, "pgm-audio");
        audioThread.start();
        draw.post(this::drawLoop);
    }

    void add(Output o) {
        synchronized (outputs) {
            Slot s = new Slot(o);
            outputs.add(s);
            prepare(s);
        }
        video.requestKeyframe();
    }

    /** Setelah ini Output tidak menerima apa pun lagi. */
    void remove(Output o) { synchronized (outputs) { outputs.removeIf(s -> s.out == o); } }

    private void prepare(Slot s) {
        if (s.ready || videoFormat == null || audioFormat == null) return;
        s.ready = true;
        s.out.formats(this, videoFormat, audioFormat);
    }

    private void prepareAll() { for (Slot s : outputs) prepare(s); }

    // ---- gambar ----

    private void drawLoop() {
        if (!running) return;
        long t = System.currentTimeMillis();
        try {
            Hub.Program p = hub.program();
            Canvas c = video.surface.lockHardwareCanvas();
            try {
                painter.paint(c, w, h, p);
            } finally {
                video.surface.unlockCanvasAndPost(c);
            }
        } catch (RuntimeException e) {
            failed(e);
            return;
        }
        draw.postDelayed(this::drawLoop, Math.max(1, 1000 / fps - (System.currentTimeMillis() - t)));
    }

    @Override public void format(MediaFormat f) { synchronized (outputs) { videoFormat = f; prepareAll(); } }

    @Override public void frame(ByteBuffer d, MediaCodec.BufferInfo i) {
        if ((i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) deliver(true, d, i);
    }

    @Override public void failed(Exception e) {
        if (failure != null || !running) return;
        failure = e.getMessage() == null ? e.toString() : e.getMessage();
        List<Slot> l;
        synchronized (outputs) { l = new ArrayList<>(outputs); }
        for (Slot s : l) s.out.failed(failure);
    }

    private void deliver(boolean isVideo, ByteBuffer src, MediaCodec.BufferInfo i) {
        boolean key = isVideo && (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        synchronized (outputs) {
            for (Slot s : outputs) {
                if (!s.ready || !(s.flowing |= key)) continue;
                src.position(i.offset);
                src.limit(i.offset + i.size);
                ByteBuffer copy = ByteBuffer.allocateDirect(i.size);
                copy.put(src);
                copy.flip();
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                info.set(0, i.size, i.presentationTimeUs, i.flags);
                s.out.sample(isVideo, copy, info);
            }
        }
    }

    // ---- suara ----

    @Override public void mixed(byte[] f) {
        if (running) sound.offer(f == null ? new byte[Sink.HEADER + Sink.SAMPLES * 2] : f);
    }

    private void audioLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long clock = -1;
        boolean ended = false;
        try {
            while (true) {
                byte[] f = ended ? null : sound.poll(20, TimeUnit.MILLISECONDS);
                boolean finish = !running && f == null && !ended;
                if (f != null || finish) {
                    int i = audio.dequeueInputBuffer(finish ? 200000 : 20000);
                    if (i >= 0) {
                        long now = System.nanoTime() / 1000;
                        // hitung dari jumlah sampel supaya rata, samakan lagi bila melenceng
                        if (clock < 0 || Math.abs(now - clock) > 150000) clock = Math.max(clock, now);
                        ByteBuffer in = audio.getInputBuffer(i);
                        in.clear();
                        if (f != null) in.put(f, Sink.HEADER, f.length - Sink.HEADER);
                        audio.queueInputBuffer(i, 0, f == null ? 0 : f.length - Sink.HEADER, clock, finish ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        clock += 20000;
                    }
                    ended = finish;
                }
                int o;
                while ((o = audio.dequeueOutputBuffer(info, ended ? 200000 : 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized (outputs) { audioFormat = audio.getOutputFormat(); prepareAll(); }
                    } else if (o >= 0) {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) deliver(false, audio.getOutputBuffer(o), info);
                        audio.releaseOutputBuffer(o, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                    }
                }
                if (ended) return;
            }
        } catch (InterruptedException | RuntimeException e) {
            failed(e instanceof RuntimeException ? (RuntimeException) e : new IllegalStateException(e));
        } finally {
            audio.release();
        }
    }

    /** Hentikan dan tunggu frame terakhir sampai ke Output. Memblokir; jangan dari thread utama. */
    void finish() {
        running = false;
        try {
            audioThread.join(1000);
            drawThread.quitSafely();
            drawThread.join(500);
        } catch (InterruptedException ignored) {
            // tetap tutup encodernya
        }
        if (failure == null) video.drain(2500);
        video.close();
        encodeThread.quitSafely();
    }
}
