package id.liveswitcher.core;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Satu koneksi WebSocket (RFC 6455), dipakai di sisi server maupun klien.
 * JPEG memakai aturan "frame terbaru menang" per sumber supaya jeda tidak menumpuk di jaringan lambat.
 * H.264 harus utuh berurutan, jadi saat tertinggal antreannya dibuang dan dilanjutkan dari keyframe.
 */
public final class WsConn {
    public interface Listener {
        void onText(WsConn c, String s);
        void onBinary(WsConn c, byte[] b);
        void onClose(WsConn c);
    }

    private static final int MAX_MESSAGE = 6 * 1024 * 1024;
    private static final int MAX_TEXT_QUEUE = 300, MAX_AUDIO_QUEUE = 15;
    private static final int MAX_STREAM_QUEUE = 75, SKIP_STREAM_QUEUE = 12;
    private static final int PING_MS = 4000, DEAD_MS = 15000;

    public final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final boolean client;
    private final ArrayDeque<String> texts = new ArrayDeque<>();
    private final ArrayDeque<byte[]> audio = new ArrayDeque<>();
    private final Map<Integer, byte[]> video = new LinkedHashMap<>();
    private final Map<Integer, ArrayDeque<byte[]>> streams = new LinkedHashMap<>();
    /** Aliran yang sudah menerima keyframe dan belum terputus. */
    private final Set<Integer> flowing = new HashSet<>();
    private byte[] pong;
    private boolean writingVideo, closed, closeAfterFlush;

    public WsConn(Socket socket, InputStream in, boolean client) throws IOException {
        this.socket = socket;
        this.in = new DataInputStream(in);
        this.out = socket.getOutputStream();
        this.client = client;
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(DEAD_MS);
    }

    public String ip() {
        return socket.getInetAddress().getHostAddress();
    }

    public synchronized void sendText(String s) {
        if (closed || closeAfterFlush) return;
        if (texts.size() >= MAX_TEXT_QUEUE) { close(); return; }
        texts.add(s);
        notifyAll();
    }

    /** Kirim pesan terakhir lalu tutup koneksi. */
    public synchronized void sendTextAndClose(String s) {
        sendText(s);
        closeAfterFlush = true;
        notifyAll();
    }

    public synchronized void sendAudio(byte[] b) {
        if (closed || closeAfterFlush) return;
        while (audio.size() >= MAX_AUDIO_QUEUE) audio.poll();
        audio.add(b);
        notifyAll();
    }

    public synchronized void sendVideo(int key, byte[] b) {
        if (closed || closeAfterFlush) return;
        video.put(key, b);
        streams.remove(key);
        flowing.remove(key);
        notifyAll();
    }

    /** @return false bila frame tidak bisa dipakai: penerima butuh keyframe dulu */
    public synchronized boolean sendStream(int key, byte[] b, boolean keyframe) {
        if (closed || closeAfterFlush) return false;
        ArrayDeque<byte[]> q = streams.get(key);
        if (q == null) streams.put(key, q = new ArrayDeque<>());
        if (keyframe) {
            if (q.size() > SKIP_STREAM_QUEUE) q.clear(); // tertinggal: lompat ke gambar terbaru
            flowing.add(key);
        } else if (q.size() >= MAX_STREAM_QUEUE) {
            q.clear();
            flowing.remove(key);
        }
        if (!flowing.contains(key)) return false;
        video.remove(key);
        q.add(b);
        notifyAll();
        return true;
    }

    /** Hentikan aliran; sendStream berikutnya harus mulai dari keyframe. */
    public synchronized void endStream(int key) {
        streams.remove(key);
        flowing.remove(key);
    }

    private byte[] nextStream() {
        for (Iterator<Map.Entry<Integer, ArrayDeque<byte[]>>> it = streams.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Integer, ArrayDeque<byte[]>> e = it.next();
            byte[] b = e.getValue().poll();
            if (b == null) continue;
            if (streams.size() > 1) { it.remove(); streams.put(e.getKey(), e.getValue()); } // bergiliran
            return b;
        }
        return null;
    }

    public synchronized boolean videoIdle() {
        return !closed && video.isEmpty() && !writingVideo && streamsEmpty();
    }

    private boolean streamsEmpty() {
        for (ArrayDeque<byte[]> q : streams.values()) if (!q.isEmpty()) return false;
        return true;
    }

    public synchronized void close() {
        if (closed) return;
        closed = true;
        notifyAll();
        try { socket.close(); } catch (IOException ignored) { }
    }

    /** Jalankan sampai koneksi putus. Memblokir thread pemanggil. */
    public void run(Listener l) {
        Thread w = new Thread(this::writeLoop, "ws-write");
        w.setDaemon(true);
        w.start();
        try {
            readLoop(l);
        } catch (IOException ignored) {
            // putus: ditangani onClose
        } finally {
            close();
            l.onClose(this);
        }
    }

    private void readLoop(Listener l) throws IOException {
        ByteArrayOutputStream parts = null;
        int partsOp = 0;
        while (true) {
            int b0 = in.readUnsignedByte(), b1 = in.readUnsignedByte();
            boolean fin = (b0 & 0x80) != 0, masked = (b1 & 0x80) != 0;
            int op = b0 & 15;
            long len = b1 & 127;
            if (len == 126) len = in.readUnsignedShort();
            else if (len == 127) len = in.readLong();
            if (len < 0 || len > MAX_MESSAGE) throw new IOException("pesan terlalu besar");
            if (masked == client) throw new IOException("mask salah");
            byte[] mask = new byte[4];
            if (masked) in.readFully(mask);
            byte[] data = new byte[(int) len];
            in.readFully(data);
            if (masked) applyMask(data, mask);

            if (op == 8) throw new EOFException();
            if (op == 9) { synchronized (this) { pong = data; notifyAll(); } continue; }
            if (op == 10) continue;
            if (op != 0) partsOp = op;
            if (!fin || op == 0) {
                if (op != 0) parts = new ByteArrayOutputStream();
                if (parts == null) throw new IOException("fragmen tanpa awal");
                if (parts.size() + data.length > MAX_MESSAGE) throw new IOException("pesan terlalu besar");
                parts.write(data, 0, data.length);
                if (!fin) continue;
                data = parts.toByteArray();
                parts = null;
            }
            if (partsOp == 1) l.onText(this, new String(data, StandardCharsets.UTF_8));
            else if (partsOp == 2) l.onBinary(this, data);
        }
    }

    private void writeLoop() {
        long lastPing = System.nanoTime();
        try {
            while (true) {
                int op;
                byte[] data;
                boolean isVideo = false;
                synchronized (this) {
                    while (true) {
                        if (closed) return;
                        long wait = PING_MS - (System.nanoTime() - lastPing) / 1000000;
                        if (pong != null) { op = 10; data = pong; pong = null; break; }
                        if (!texts.isEmpty()) { op = 1; data = texts.poll().getBytes(StandardCharsets.UTF_8); break; }
                        if (closeAfterFlush) { op = 8; data = new byte[0]; break; }
                        if (wait <= 0) { op = 9; data = new byte[0]; lastPing = System.nanoTime(); break; }
                        if (!audio.isEmpty()) { op = 2; data = audio.poll(); break; }
                        if (!video.isEmpty()) {
                            Iterator<byte[]> it = video.values().iterator();
                            op = 2; data = it.next(); it.remove();
                            isVideo = writingVideo = true;
                            break;
                        }
                        if ((data = nextStream()) != null) { op = 2; isVideo = writingVideo = true; break; }
                        wait(wait);
                    }
                }
                writeFrame(op, data);
                if (op == 8) { close(); return; }
                if (isVideo) synchronized (this) { writingVideo = false; }
            }
        } catch (IOException | InterruptedException e) {
            close();
        }
    }

    private void writeFrame(int op, byte[] data) throws IOException {
        byte[] h = new byte[14];
        int n = 0, m = client ? 0x80 : 0;
        h[n++] = (byte) (0x80 | op);
        if (data.length < 126) h[n++] = (byte) (m | data.length);
        else if (data.length < 65536) {
            h[n++] = (byte) (m | 126);
            h[n++] = (byte) (data.length >> 8);
            h[n++] = (byte) data.length;
        } else {
            h[n++] = (byte) (m | 127);
            for (int i = 7; i >= 0; i--) h[n++] = (byte) ((long) data.length >> (8 * i));
        }
        byte[] body = data;
        if (client) {
            byte[] mask = new byte[4];
            ThreadLocalRandom.current().nextBytes(mask);
            for (byte b : mask) h[n++] = b;
            body = data.clone();
            applyMask(body, mask);
        }
        byte[] head = new byte[n];
        System.arraycopy(h, 0, head, 0, n);
        if (body.length < 4096) {
            byte[] all = new byte[n + body.length];
            System.arraycopy(head, 0, all, 0, n);
            System.arraycopy(body, 0, all, n, body.length);
            out.write(all);
        } else {
            out.write(head);
            out.write(body);
        }
        out.flush();
    }

    private static void applyMask(byte[] d, byte[] m) {
        for (int i = 0; i < d.length; i++) d[i] ^= m[i & 3];
    }
}
