package id.liveswitcher.core;

import java.util.HashMap;
import java.util.Map;

/** Mencampur audio dari beberapa sumber menjadi satu aliran mono, 20 ms per potong. */
final class AudioMixer {
    interface Out {
        /** Dipanggil setiap 20 ms; null bila hening. */
        void mixed(byte[] frame);
    }

    private static final int CAP = Sink.SAMPLE_RATE / 2;
    private static final int START = Sink.SAMPLES * 3, MAX = Sink.SAMPLES * 15, TRIM = Sink.SAMPLES * 4;

    private static final class Track {
        final short[] ring = new short[CAP];
        int read, count, level;
        boolean on, playing;
        float gain = 1f, current = 0f;
    }

    private final Map<Integer, Track> tracks = new HashMap<>();
    private final Out out;
    private volatile boolean running = true;

    AudioMixer(Out out) {
        this.out = out;
        Thread t = new Thread(this::loop, "mixer");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    void stop() { running = false; }

    private Track track(int id) {
        Track t = tracks.get(id);
        if (t == null) tracks.put(id, t = new Track());
        return t;
    }

    synchronized void set(int id, boolean on, float gain) {
        Track t = track(id);
        t.on = on;
        t.gain = gain;
    }

    synchronized void remove(int id) { tracks.remove(id); }

    /** Puncak level 0-100 sejak panggilan terakhir. */
    synchronized int takeLevel(int id) {
        Track t = tracks.get(id);
        if (t == null) return 0;
        int v = t.level;
        t.level = 0;
        return v * 100 / 32768;
    }

    synchronized void push(int id, byte[] f) {
        Track t = track(id);
        int n = (f.length - Sink.HEADER) / 2, peak = 0;
        for (int i = 0, p = Sink.HEADER; i < n; i++, p += 2) {
            short s = (short) ((f[p] & 255) | (f[p + 1] << 8));
            peak = Math.max(peak, Math.abs((int) s));
            if (t.count < CAP) t.ring[(t.read + t.count++) % CAP] = s;
        }
        t.level = Math.max(t.level, peak);
        if (t.count > MAX) {           // jeda menumpuk: buang yang lama
            int drop = t.count - TRIM;
            t.read = (t.read + drop) % CAP;
            t.count = TRIM;
        }
    }

    private synchronized byte[] mix() {
        int[] sum = new int[Sink.SAMPLES];
        boolean any = false;
        for (Track t : tracks.values()) {
            if (!t.playing && t.count >= START) t.playing = true;
            if (!t.playing) continue;
            if (t.count < Sink.SAMPLES) { t.playing = false; continue; }
            float target = t.on ? t.gain : 0f, step = (target - t.current) / Sink.SAMPLES;
            boolean audible = t.on || t.current > 0.0005f;
            for (int i = 0; i < Sink.SAMPLES; i++) {
                if (audible) {
                    t.current += step;
                    sum[i] += (int) (t.ring[t.read] * t.current);
                }
                t.read = (t.read + 1) % CAP;
            }
            t.current = target;
            t.count -= Sink.SAMPLES;
            any |= audible;
        }
        if (!any) return null;
        byte[] f = new byte[Sink.HEADER + Sink.SAMPLES * 2];
        f[0] = Sink.AUDIO;
        for (int i = 0, p = Sink.HEADER; i < Sink.SAMPLES; i++) {
            int s = Math.max(-32768, Math.min(32767, sum[i]));
            f[p++] = (byte) s;
            f[p++] = (byte) (s >> 8);
        }
        return f;
    }

    private void loop() {
        long next = System.nanoTime();
        while (running) {
            next += 20000000L;
            long d = next - System.nanoTime();
            if (d < -500000000L) next = System.nanoTime();
            else if (d > 0) {
                try { Thread.sleep(d / 1000000, (int) (d % 1000000)); } catch (InterruptedException e) { return; }
            }
            out.mixed(mix());
        }
    }
}
