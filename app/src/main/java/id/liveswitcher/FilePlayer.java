package id.liveswitcher;

import android.graphics.ImageFormat;
import android.media.AudioFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;

import id.liveswitcher.core.Sink;

/** Memutar video atau menampilkan gambar dari galeri sebagai sumber di switcher. */
final class FilePlayer {
    interface Events {
        void position(int at, int length, boolean paused);
        void failed(String why);
    }

    private static final long AHEAD_US = 160000, WAIT_US = 10000;

    private final File file;
    private final Sink sink;
    private final Events events;
    private final HandlerThread frameThread = new HandlerThread("file-frame");
    private final Handler frames;
    private final FrameSender sender;
    private final boolean picture;
    private volatile boolean running = true, paused, loop;
    private volatile byte[] still;
    /** nanoTime saat posisi 0; digeser setiap kali dijeda. */
    private volatile long zeroNs;
    private final Object pauseLock = new Object();
    private volatile String error = "";

    FilePlayer(File file, boolean loop, Sink sink, Events events) {
        this.file = file;
        this.loop = loop;
        this.sink = sink;
        this.events = events;
        picture = file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".jpg");
        frameThread.start();
        frames = new Handler(frameThread.getLooper());
        sender = new FrameSender(sink, frames, 30);
        new Thread(this::run, "file-play").start();
    }

    void loop(boolean on) { loop = on; }

    void pause(boolean on) {
        synchronized (pauseLock) {
            if (on == paused) return;
            paused = on;
            pauseLock.notifyAll();
        }
    }

    /** Mode JPEG/H.264 berubah: gambar yang diam perlu dikirim ulang. */
    void refresh() {
        frames.post(() -> {
            byte[] s = still;
            if (s != null) sink.video(s.clone());
            else if (paused || !playing) sender.resend();
        });
    }

    void stop() {
        running = false;
        synchronized (pauseLock) { pauseLock.notifyAll(); }
        frames.post(() -> {
            sender.close();
            frameThread.quitSafely();
        });
    }

    private volatile boolean playing;

    private void run() {
        try {
            if (picture) {
                byte[] d = Files.readAllBytes(file.toPath()), f = new byte[Sink.HEADER + d.length];
                f[0] = Sink.VIDEO;
                System.arraycopy(d, 0, f, Sink.HEADER, d.length);
                sink.source("file", "none");
                still = f;
                sink.video(f.clone());
                events.position(0, 0, false);
                return;
            }
            do {
                playing = true;
                playOnce();
                playing = false;
            } while (running && loop && error.isEmpty());
        } catch (IOException | RuntimeException e) {
            error = "File ini tidak bisa diputar di HP ini.";
        }
        if (running && !error.isEmpty()) events.failed(error);
    }

    private static int track(MediaExtractor x, String type) {
        for (int i = 0; i < x.getTrackCount(); i++) {
            String m = x.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith(type)) return i;
        }
        return -1;
    }

    private void playOnce() throws IOException {
        MediaExtractor v = new MediaExtractor(), a = new MediaExtractor();
        try {
            v.setDataSource(file.getPath());
            a.setDataSource(file.getPath());
            int vt = track(v, "video/"), at = track(a, "audio/");
            if (vt < 0 && at < 0) throw new IOException("tanpa gambar dan suara");
            MediaFormat any = vt >= 0 ? v.getTrackFormat(vt) : a.getTrackFormat(at);
            int length = any.containsKey(MediaFormat.KEY_DURATION) ? (int) (any.getLong(MediaFormat.KEY_DURATION) / 1000000) : 0;
            sink.source(vt >= 0 ? "file" : "none", at >= 0 ? "file" : "none");
            CountDownLatch done = new CountDownLatch(2);
            zeroNs = System.nanoTime() + 200000000L; // waktu menyiapkan decoder
            Thread tv = new Thread(() -> { try { if (vt >= 0) video(v, vt); } catch (IOException | RuntimeException e) { fail(); } finally { done.countDown(); } }, "file-video");
            Thread ta = new Thread(() -> { try { if (at >= 0) audio(a, at); } catch (IOException | RuntimeException e) { fail(); } finally { done.countDown(); } }, "file-audio");
            tv.start();
            ta.start();
            while (done.getCount() > 0) {
                holdWhilePaused(length);
                events.position((int) Math.max(0, positionUs() / 1000000), length, false);
                if (done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) break;
            }
            if (running) events.position(0, 0, false); // selesai
        } catch (InterruptedException e) {
            running = false;
        } finally {
            v.release();
            a.release();
        }
    }

    private void fail() { if (running) error = "File ini tidak bisa diputar di HP ini."; }

    private long positionUs() { return (System.nanoTime() - zeroNs) / 1000; }

    /** Hanya thread pengatur yang menggeser waktu, thread lain cukup menunggu. */
    private void holdWhilePaused(int length) throws InterruptedException {
        if (!paused) return;
        long from = System.nanoTime();
        synchronized (pauseLock) {
            int at = (int) Math.max(0, positionUs() / 1000000);
            events.position(at, length, true);
            while (paused && running) pauseLock.wait();
            zeroNs += System.nanoTime() - from;
            shifts++;
            pauseLock.notifyAll();
        }
    }

    private int shifts;

    /** Tunggu sampai saatnya frame dengan waktu ini diputar. @return false bila dihentikan */
    private boolean until(long us) throws InterruptedException {
        while (running && error.isEmpty()) {
            synchronized (pauseLock) {
                if (paused) {
                    int s = shifts;
                    while (running && shifts == s) pauseLock.wait(500);
                    continue;
                }
            }
            long wait = us - positionUs();
            if (wait <= 0) return true;
            Thread.sleep(Math.min(100, Math.max(1, wait / 1000)));
        }
        return false;
    }

    private void video(MediaExtractor x, int track) throws IOException {
        x.selectTrack(track);
        MediaFormat f = x.getTrackFormat(track);
        int rot = f.containsKey(MediaFormat.KEY_ROTATION) ? f.getInteger(MediaFormat.KEY_ROTATION) / 90 & 3 : 0;
        ImageReader reader = ImageReader.newInstance(f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT), ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(r -> {
            try (Image i = r.acquireLatestImage()) {
                if (i != null && running) sender.send(i, rot);
            } catch (RuntimeException e) {
                if (running && !closing) fail(); // misalnya video HDR 10-bit yang tidak bisa dibaca sebagai YUV biasa
            }
        }, frames);
        MediaCodec c = null;
        try {
            c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
            c.configure(f, reader.getSurface(), null, 0);
            c.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean fed = false;
            while (running && error.isEmpty()) {
                if (!fed) fed = feed(x, c);
                int o = c.dequeueOutputBuffer(info, WAIT_US);
                if (o < 0) continue;
                boolean show = info.size > 0 && until(info.presentationTimeUs) && positionUs() - info.presentationTimeUs < 150000;
                c.releaseOutputBuffer(o, show);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            Thread.sleep(80); // beri waktu frame terakhir sampai ke pembaca
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (c != null) c.release();
            closing = true;
            CountDownLatch l = new CountDownLatch(1);
            if (!frames.post(() -> { reader.close(); l.countDown(); })) reader.close();
            else try { l.await(1, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            closing = false;
        }
    }

    private volatile boolean closing;

    /** @return true setelah data habis */
    private static boolean feed(MediaExtractor x, MediaCodec c) {
        int i = c.dequeueInputBuffer(0);
        if (i < 0) return false;
        int n = x.readSampleData(c.getInputBuffer(i), 0);
        c.queueInputBuffer(i, 0, Math.max(0, n), Math.max(0, x.getSampleTime()), n < 0 ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
        if (n >= 0) x.advance();
        return n < 0;
    }

    private void audio(MediaExtractor x, int track) throws IOException {
        x.selectTrack(track);
        MediaFormat f = x.getTrackFormat(track);
        MediaCodec c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
        try {
            c.configure(f, null, null, 0);
            c.start();
            int rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            boolean floats = false, fed = false;
            byte[] out = new byte[Sink.HEADER + Sink.SAMPLES * 2];
            out[0] = Sink.AUDIO;
            int filled = 0;
            double at = 0; // posisi baca dalam sampel masukan, untuk mengubah laju ke 44,1 kHz
            float prev = 0;
            long sent = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running && error.isEmpty()) {
                if (!fed) fed = feed(x, c);
                int o = c.dequeueOutputBuffer(info, WAIT_US);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat n = c.getOutputFormat();
                    rate = n.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels = n.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    floats = n.containsKey(MediaFormat.KEY_PCM_ENCODING) && n.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT;
                }
                if (o < 0) continue;
                ByteBuffer b = c.getOutputBuffer(o);
                b.position(info.offset);
                b.limit(info.offset + info.size);
                b.order(ByteOrder.nativeOrder());
                float[] mono = new float[info.size / (floats ? 4 : 2) / Math.max(1, channels)];
                if (floats) {
                    java.nio.FloatBuffer s = b.asFloatBuffer();
                    for (int i = 0; i < mono.length; i++) { for (int k = 0; k < channels; k++) mono[i] += s.get() * 32767; mono[i] /= channels; }
                } else {
                    ShortBuffer s = b.asShortBuffer();
                    for (int i = 0; i < mono.length; i++) { for (int k = 0; k < channels; k++) mono[i] += s.get(); mono[i] /= channels; }
                }
                c.releaseOutputBuffer(o, false);
                double step = rate / (double) Sink.SAMPLE_RATE;
                for (; at < mono.length; at += step) {
                    int i = (int) at;
                    float p0 = i == 0 ? prev : mono[i - 1], v = p0 + (mono[i] - p0) * (float) (at - i);
                    int s = Math.max(-32768, Math.min(32767, Math.round(v)));
                    out[Sink.HEADER + filled * 2] = (byte) s;
                    out[Sink.HEADER + filled * 2 + 1] = (byte) (s >> 8);
                    if (++filled < Sink.SAMPLES) continue;
                    filled = 0;
                    if (!until(sent * 20000 - AHEAD_US)) return;
                    sent++;
                    sink.audio(out.clone());
                }
                if (mono.length > 0) { at -= mono.length; prev = mono[mono.length - 1]; }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            c.release();
        }
    }
}
