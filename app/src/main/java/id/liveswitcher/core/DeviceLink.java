package id.liveswitcher.core;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** Sisi perangkat: menyambung ke server, menyambung ulang otomatis bila putus. */
public final class DeviceLink implements Sink, WsConn.Listener {
    public enum State { CONNECTING, CONNECTED, BAD_PIN, LOCKED, FULL, KICKED }

    public interface Events {
        void changed();
        /** Operator mengatur kamera: facing back|front, zoom persen, torch 0|1. */
        void camera(String what, String value);
    }

    private final String host, pin, uuid, name;
    private final int port;
    private final Events events;
    private volatile WsConn conn;
    private volatile boolean running = true, live, audioLive, h264;
    private volatile Quality quality = Quality.mid;
    private volatile State state = State.CONNECTING;
    private volatile int number;
    private volatile String video = "none", audio = "none", camera = "-";

    public DeviceLink(String host, int port, String pin, String uuid, String name, Events events) {
        this.host = host;
        this.port = port;
        this.pin = pin;
        this.uuid = uuid;
        this.name = name;
        this.events = events;
        Thread t = new Thread(this::loop, "device-link");
        t.setDaemon(true);
        t.start();
    }

    public State state() { return state; }
    public int number() { return number; }
    public boolean audioLive() { return audioLive; }

    public void stop() {
        running = false;
        WsConn c = conn;
        if (c != null) c.close();
    }

    private void loop() {
        while (running) {
            try (Socket s = new Socket()) {
                s.setSendBufferSize(128 * 1024);
                s.connect(new InetSocketAddress(host, port), 4000);
                s.setSoTimeout(8000);
                InputStream in = new BufferedInputStream(s.getInputStream(), 16384);
                byte[] k = new byte[16];
                ThreadLocalRandom.current().nextBytes(k);
                String key = Base64.getEncoder().encodeToString(k);
                s.getOutputStream().write(("GET /ws HTTP/1.1\r\nHost: " + s.getInetAddress().getHostAddress() + ":" + port
                        + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: "
                        + key + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                String status = HttpServer.readLine(in);
                Map<String, String> h = HttpServer.readHeaders(in);
                if (!status.contains(" 101 ") || !HttpServer.accept(key).equals(h.get("sec-websocket-accept")))
                    throw new IOException("bukan server LiveSwitcher");
                WsConn c = new WsConn(s, in, true);
                c.sendText("hello device " + pin + " " + uuid + " " + URLEncoder.encode(name, "UTF-8"));
                conn = c;
                if (!running) return;
                c.run(this);
            } catch (IOException ignored) {
                // dicoba lagi di bawah
            }
            if (!running) return;
            try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    private void fatal(State s) {
        running = false;
        state = s;
        events.changed();
    }

    @Override public void onText(WsConn c, String s) {
        String[] a = s.split(" ");
        switch (a[0]) {
            case "ok":
                number = Integer.parseInt(a[1]);
                synchronized (this) { // jangan sampai menimpa pilihan yang baru dibuat di source()
                    state = State.CONNECTED;
                    c.sendText("src " + video + " " + audio);
                    c.sendText("camstate " + camera);
                }
                break;
            case "set":
                quality = Quality.of(a[1]);
                live = a[2].equals("1");
                audioLive = a[3].equals("1");
                h264 = a.length > 4 && a[4].equals("h264");
                break;
            case "err": fatal(a[1].equals("pin") ? State.BAD_PIN : a[1].equals("lock") ? State.LOCKED : State.FULL); return;
            case "cam": events.camera(a[1], a[2]); return;
            case "kick": fatal(State.KICKED); return;
            default: return;
        }
        events.changed();
    }

    @Override public void onBinary(WsConn c, byte[] b) { }

    @Override public void onClose(WsConn c) {
        conn = null;
        live = audioLive = h264 = false;
        if (state == State.CONNECTED) state = State.CONNECTING;
        events.changed();
    }

    @Override public boolean videoReady() {
        WsConn c = conn;
        return c != null && state == State.CONNECTED && c.videoIdle();
    }

    @Override public void video(byte[] f) {
        WsConn c = conn;
        if (c != null && state == State.CONNECTED) c.sendVideo(0, f);
    }

    @Override public boolean stream(byte[] f) {
        WsConn c = conn;
        return c != null && state == State.CONNECTED && c.sendStream(0, f, f[3] == 1);
    }

    @Override public boolean h264() { return h264; }

    @Override public void audio(byte[] f) {
        WsConn c = conn;
        if (c != null && state == State.CONNECTED) c.sendAudio(f);
    }

    @Override public Quality quality() { return quality; }
    @Override public boolean live() { return live; }

    @Override public synchronized void camera(String s) {
        camera = s;
        WsConn c = conn;
        if (c != null && state == State.CONNECTED) c.sendText("camstate " + s);
    }

    @Override public void info(String s) {
        WsConn c = conn;
        if (c != null && state == State.CONNECTED) c.sendText("info " + s);
    }

    @Override public synchronized void source(String v, String a) {
        video = v;
        audio = a;
        WsConn c = conn;
        if (c != null && state == State.CONNECTED) c.sendText("src " + v + " " + a);
    }
}
