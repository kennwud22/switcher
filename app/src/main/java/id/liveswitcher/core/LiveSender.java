package id.liveswitcher.core;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;

/** Mengirim tayangan ke layanan siaran lewat RTMP dan menyambung ulang sendiri bila putus. */
public final class LiveSender {
    public interface Events {
        /** state: connecting | on | retry | failed. failed berarti berhenti. */
        void live(String state, String note);
    }

    private static final int MAX_QUEUE_MS = 4000;
    private static final int[] WAIT = {2, 4, 8, 15};

    private static final class Item {
        final boolean video, key;
        final int ms;
        final byte[] data;
        Item(boolean video, boolean key, int ms, byte[] data) { this.video = video; this.key = key; this.ms = ms; this.data = data; }
    }

    private final String url, key;
    private final Events events;
    private final ArrayDeque<Item> queue = new ArrayDeque<>();
    private byte[] avcC, asc;
    private int w, h, fps, videoBits, audioBits;
    private boolean needKey = true;
    private volatile boolean running = true;
    private volatile Rtmp rtmp;

    public LiveSender(String url, String key, Events events) {
        this.url = url;
        this.key = key;
        this.events = events;
    }

    /** sps dan pps tanpa kode awal. Mulai menyambung. */
    public synchronized void start(byte[] sps, byte[] pps, byte[] audioConfig, int w, int h, int fps, int videoBits, int audioBits) {
        if (avcC != null) return;
        avcC = new byte[11 + sps.length + pps.length];
        int o = 0;
        byte[] head = {1, sps[1], sps[2], sps[3], (byte) 0xFF, (byte) 0xE1, (byte) (sps.length >> 8), (byte) sps.length};
        for (byte b : head) avcC[o++] = b;
        for (byte b : sps) avcC[o++] = b;
        avcC[o++] = 1;
        avcC[o++] = (byte) (pps.length >> 8);
        avcC[o++] = (byte) pps.length;
        for (byte b : pps) avcC[o++] = b;
        asc = audioConfig;
        this.w = w;
        this.h = h;
        this.fps = fps;
        this.videoBits = videoBits;
        this.audioBits = audioBits;
        Thread t = new Thread(this::loop, "rtmp-send");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        synchronized (queue) { queue.notifyAll(); }
        Rtmp r = rtmp;
        if (r != null) r.close("Dihentikan.");
    }

    /** NAL video (tanpa kode awal) dalam satu frame. */
    public void video(long ms, boolean keyframe, List<byte[]> nals) {
        int n = 0;
        for (byte[] x : nals) n += 4 + x.length;
        byte[] b = new byte[n];
        int o = 0;
        for (byte[] x : nals) {
            for (int s = 24; s >= 0; s -= 8) b[o++] = (byte) (x.length >> s);
            System.arraycopy(x, 0, b, o, x.length);
            o += x.length;
        }
        add(new Item(true, keyframe, (int) ms, b));
    }

    public void audio(long ms, byte[] aac) { add(new Item(false, false, (int) ms, aac)); }

    private void add(Item i) {
        synchronized (queue) {
            if (rtmp == null) { queue.clear(); needKey = true; return; }
            if (!queue.isEmpty() && i.ms - queue.peek().ms > MAX_QUEUE_MS) { // unggahan tertinggal: lompat ke keyframe berikutnya
                queue.clear();
                needKey = true;
            }
            if (needKey) {
                if (!i.key) return;
                needKey = false;
            }
            queue.add(i);
            queue.notifyAll();
        }
    }

    private void loop() {
        int tries = 0;
        String why = "";
        while (running) {
            events.live(tries == 0 ? "connecting" : "retry", why);
            try {
                Rtmp r = new Rtmp(url, key);
                r.meta(w, h, fps, videoBits, audioBits);
                r.video(0, true, true, avcC);
                r.audio(0, true, asc);
                synchronized (queue) { queue.clear(); needKey = true; rtmp = r; }
                events.live("on", "");
                long since = System.currentTimeMillis();
                why = pump(r);
                if (System.currentTimeMillis() - since > 20000) tries = 0;
            } catch (Rtmp.Rejected e) {
                if (running) events.live("failed", e.getMessage());
                running = false;
                return;
            } catch (IOException | RuntimeException e) {
                why = explain(e);
            } finally {
                Rtmp r = rtmp;
                synchronized (queue) { rtmp = null; queue.clear(); }
                if (r != null) r.close("");
            }
            if (!running) return;
            events.live("retry", why);
            int s = WAIT[Math.min(tries++, WAIT.length - 1)];
            try { Thread.sleep(s * 1000L); } catch (InterruptedException e) { return; }
        }
    }

    private static String explain(Exception e) {
        if (e instanceof java.net.UnknownHostException) return "Server siaran tidak ditemukan. Cek alamat dan internet HP server.";
        if (e instanceof java.net.ConnectException || e instanceof java.net.NoRouteToHostException || e instanceof java.net.SocketTimeoutException)
            return "Server siaran tidak menjawab. Cek alamat dan internet HP server.";
        if (e instanceof javax.net.ssl.SSLException) return "Sambungan aman ke server siaran gagal.";
        if (e instanceof java.io.EOFException || e instanceof java.net.SocketException) return "Server siaran memutus sambungan. Cek kunci siaran dan internet.";
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }

    private String pump(Rtmp r) throws IOException {
        int base = -1;
        while (running) {
            Item i;
            synchronized (queue) {
                while (running && r.open() && queue.isEmpty()) {
                    try { queue.wait(500); } catch (InterruptedException e) { return ""; }
                }
                i = queue.poll();
            }
            if (!r.open()) return r.why();
            if (i == null) continue;
            if (base < 0) base = i.ms;
            int ms = Math.max(0, i.ms - base);
            if (i.video) r.video(ms, i.key, false, i.data);
            else r.audio(ms, false, i.data);
        }
        return "";
    }
}
