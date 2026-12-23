package id.liveswitcher;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Canvas;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import id.liveswitcher.core.Hub;
import id.liveswitcher.core.Quality;
import id.liveswitcher.core.Sink;

/** Merekam tayangan akhir (gambar, teks, logo, campuran suara) ke MP4 di HP server. */
final class Recorder implements Hub.AudioTap, H264Encoder.Out {
    interface Done { void done(String note); }

    private static final class Sample {
        final boolean video;
        final ByteBuffer data;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        Sample(boolean video, ByteBuffer src, MediaCodec.BufferInfo i) {
            this.video = video;
            src.position(i.offset);
            src.limit(i.offset + i.size);
            data = ByteBuffer.allocateDirect(i.size);
            data.put(src);
            data.flip();
            info.set(0, i.size, i.presentationTimeUs, i.flags);
        }
    }

    private static final int AUDIO_BITRATE = 96000;

    private final Context ctx;
    private final Hub hub;
    private final Done done;
    private final int w, h, fps;
    private final HandlerThread drawThread = new HandlerThread("rec-draw"), encodeThread = new HandlerThread("rec-encode");
    private final Handler draw;
    private final H264Encoder video;
    private final MediaCodec audio;
    private final Thread audioThread;
    private final ArrayBlockingQueue<byte[]> sound = new ArrayBlockingQueue<>(100);
    private final ProgramPainter painter = new ProgramPainter();
    private final String name = "LiveSwitcher_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date()) + ".mp4";
    private final Uri uri;
    private final File file;
    private final ParcelFileDescriptor fd;
    private final Object muxLock = new Object();
    private final MediaMuxer muxer;
    private List<Sample> early = new ArrayList<>();
    private MediaFormat videoFormat, audioFormat;
    private int videoTrack, audioTrack;
    private long zeroUs = -1, lastVideoUs = -1, lastAudioUs = -1;
    private boolean started;
    private volatile boolean running = true;
    private volatile String failure;

    Recorder(Context ctx, Hub hub, Quality q, boolean portrait, Done done) throws IOException {
        this.ctx = ctx;
        this.hub = hub;
        this.done = done;
        boolean big = q == Quality.high;
        int a = big ? 1920 : 1280, b = big ? 1080 : 720;
        w = portrait ? b : a;
        h = portrait ? a : b;
        fps = Math.max(20, q.fps);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/LiveSwitcher");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = ctx.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("Penyimpanan menolak file rekaman.");
            file = null;
            fd = ctx.getContentResolver().openFileDescriptor(uri, "rw");
        } else {
            uri = null;
            file = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), name);
            fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE);
        }
        if (fd == null) throw new IOException("File rekaman tidak bisa dibuka.");
        drawThread.start();
        encodeThread.start();
        draw = new Handler(drawThread.getLooper());
        MediaMuxer m = null;
        MediaCodec au = null;
        H264Encoder ve = null;
        try {
            m = new MediaMuxer(fd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, Sink.SAMPLE_RATE, 1);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            au = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            au.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            ve = new H264Encoder(w, h, fps, big ? 8000000 : 4000000, true, new Handler(encodeThread.getLooper()), this);
            au.start();
        } catch (IOException | RuntimeException e) {
            if (ve != null) ve.close();
            if (au != null) au.release();
            if (m != null) m.release();
            drawThread.quitSafely();
            encodeThread.quitSafely();
            fd.close();
            discard();
            throw new IOException("Perekam tidak bisa dimulai: " + e.getMessage(), e);
        }
        muxer = m;
        audio = au;
        video = ve;
        audioThread = new Thread(this::audioLoop, "rec-audio");
        audioThread.start();
        draw.post(this::drawLoop);
    }

    private static long nowUs() { return System.nanoTime() / 1000; }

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

    @Override public void format(MediaFormat f) {
        synchronized (muxLock) { videoFormat = f; startMuxer(); }
    }

    @Override public void frame(ByteBuffer d, MediaCodec.BufferInfo i) {
        if ((i.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) write(new Sample(true, d, i));
    }

    @Override public void failed(Exception e) {
        if (failure != null || !running) return;
        failure = e.getMessage() == null ? e.toString() : e.getMessage();
        stop();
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
                        long now = nowUs();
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
                        synchronized (muxLock) { audioFormat = audio.getOutputFormat(); startMuxer(); }
                    } else if (o >= 0) {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) write(new Sample(false, audio.getOutputBuffer(o), info));
                        audio.releaseOutputBuffer(o, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                    }
                }
                if (ended) return;
            }
        } catch (InterruptedException | RuntimeException e) {
            if (running) new Thread(() -> failed(e)).start();
        } finally {
            audio.release();
        }
    }

    // ---- file ----

    private void startMuxer() {
        if (started || videoFormat == null || audioFormat == null) return;
        videoTrack = muxer.addTrack(videoFormat);
        audioTrack = muxer.addTrack(audioFormat);
        muxer.start();
        started = true;
        long first = Long.MAX_VALUE;
        for (Sample s : early) first = Math.min(first, s.info.presentationTimeUs);
        List<Sample> e = early;
        early = null;
        zeroUs = first == Long.MAX_VALUE ? -1 : first;
        for (Sample s : e) write(s);
    }

    private void write(Sample s) {
        synchronized (muxLock) {
            if (!started) { early.add(s); return; }
            if (muxClosed) return;
            if (zeroUs < 0) zeroUs = s.info.presentationTimeUs;
            long t = Math.max(0, s.info.presentationTimeUs - zeroUs);
            if (s.video) t = lastVideoUs = Math.max(t, lastVideoUs + 1);
            else t = lastAudioUs = Math.max(t, lastAudioUs + 1);
            s.info.presentationTimeUs = t;
            try {
                muxer.writeSampleData(s.video ? videoTrack : audioTrack, s.data, s.info);
            } catch (RuntimeException e) {
                muxClosed = true;
                new Thread(() -> failed(new IOException("Penyimpanan penuh atau tidak bisa ditulis."))).start();
            }
        }
    }

    private boolean muxClosed;
    private Thread finisher;

    /** Menutup file di latar belakang; hasilnya lewat Done. */
    synchronized void stop() {
        if (finisher != null) return;
        running = false;
        finisher = new Thread(this::finish, "rec-finish");
        finisher.start();
    }

    /** Tunggu file selesai ditutup, dipakai saat layanan dimatikan. */
    void join(long ms) {
        Thread t;
        synchronized (this) { t = finisher; }
        try { if (t != null) t.join(ms); } catch (InterruptedException ignored) { }
    }

    private void finish() {
        try {
            audioThread.join(3000);
            drawThread.quitSafely();
            drawThread.join(1000);
            Thread.sleep(150); // beri waktu frame terakhir keluar dari encoder
        } catch (InterruptedException ignored) {
            // tetap tutup filenya
        }
        video.close();
        encodeThread.quitSafely();
        boolean ok = false;
        synchronized (muxLock) {
            muxClosed = true;
            try {
                if (started) { muxer.stop(); ok = lastVideoUs > 0; }
            } catch (IllegalStateException ignored) {
                // file tidak utuh
            }
            muxer.release();
        }
        try { fd.close(); } catch (IOException ignored) { }
        String where = Build.VERSION.SDK_INT >= 29 ? "Movies/LiveSwitcher/" + name : String.valueOf(file);
        if (ok) publish();
        else discard();
        done.done(ok ? (failure == null ? "" : "Rekaman berhenti: " + failure + " ") + "Tersimpan di " + where
                : "Rekaman gagal: " + (failure == null ? "tidak ada gambar yang terekam." : failure));
    }

    private void publish() {
        if (uri == null) return;
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        ctx.getContentResolver().update(uri, v, null, null);
    }

    private void discard() {
        ContentResolver r = ctx.getContentResolver();
        if (uri != null) r.delete(uri, null, null);
        else if (file != null && !file.delete()) file.deleteOnExit();
    }
}
