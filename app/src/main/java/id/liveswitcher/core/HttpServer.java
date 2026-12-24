package id.liveswitcher.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Server HTTP + WebSocket kecil di satu port. */
public final class HttpServer {
    public interface Assets { InputStream open(String name) throws IOException; }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_CONN = 80;

    private final ServerSocket ss;
    private final Hub hub;
    private final Assets assets;
    private final AtomicInteger open = new AtomicInteger();

    public HttpServer(int firstPort, Hub hub, Assets assets) throws IOException {
        this.hub = hub;
        this.assets = assets;
        this.ss = bind(firstPort);
        Thread t = new Thread(this::acceptLoop, "http-accept");
        t.setDaemon(true);
        t.start();
    }

    /** Coba 10 port berurutan bila port pertama terpakai aplikasi lain. */
    private static ServerSocket bind(int first) throws IOException {
        IOException last = null;
        for (int p = first; p < first + 10; p++) {
            ServerSocket s = new ServerSocket();
            try {
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(p));
                return s;
            } catch (IOException e) {
                s.close();
                last = e;
            }
        }
        throw last;
    }

    public int port() { return ss.getLocalPort(); }

    public void stop() {
        try { ss.close(); } catch (IOException ignored) { }
    }

    private void acceptLoop() {
        while (!ss.isClosed()) {
            Socket s;
            try {
                s = ss.accept();
            } catch (IOException e) {
                if (ss.isClosed()) return;
                try { Thread.sleep(50); } catch (InterruptedException x) { return; }
                continue;
            }
            if (open.incrementAndGet() > MAX_CONN) {
                open.decrementAndGet();
                try { s.close(); } catch (IOException ignored) { }
                continue;
            }
            Thread t = new Thread(() -> {
                try {
                    serve(s);
                } catch (IOException | RuntimeException ignored) {
                    // koneksi rusak: cukup ditutup
                } finally {
                    open.decrementAndGet();
                    try { s.close(); } catch (IOException ignored) { }
                }
            }, "http-conn");
            t.setDaemon(true);
            t.start();
        }
    }

    static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0 || b.length() > 8192) throw new IOException("baris rusak");
            if (c != '\r') b.append((char) c);
        }
        return b.toString();
    }

    static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> h = new HashMap<>();
        for (String l; !(l = readLine(in)).isEmpty(); ) {
            if (h.size() > 100) throw new IOException("terlalu banyak header");
            int i = l.indexOf(':');
            if (i > 0) h.put(l.substring(0, i).trim().toLowerCase(Locale.ROOT), l.substring(i + 1).trim());
        }
        return h;
    }

    static String accept(String key) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void serve(Socket s) throws IOException {
        s.setSoTimeout(10000);
        s.setTcpNoDelay(true);
        InputStream in = new BufferedInputStream(s.getInputStream(), 65536);
        String[] req = readLine(in).split(" ");
        Map<String, String> h = readHeaders(in);
        if (req.length < 2) return;
        String path = req[1].split("\\?")[0];

        String host = h.containsKey("host") ? h.get("host") : "";
        // hanya alamat IP / localhost: mencegah situs luar menyusup lewat DNS rebinding
        if (!host.matches("(\\d{1,3}(\\.\\d{1,3}){3}|localhost)(:\\d+)?")) { reply(s, "403 Forbidden", "text/plain", "Buka lewat alamat IP.".getBytes(StandardCharsets.UTF_8)); return; }

        if (path.equals("/ws")) {
            String key = h.get("sec-websocket-key"), origin = h.get("origin");
            if (key == null || (origin != null && !origin.equals("http://" + host))) {
                reply(s, "403 Forbidden", "text/plain", new byte[0]);
                return;
            }
            // penyangga kecil supaya frame basi tidak menumpuk di jaringan lambat
            s.setSendBufferSize(128 * 1024);
            s.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                    + accept(key) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            WsConn c = new WsConn(s, in, false);
            hub.opened(c);
            c.run(hub);
            return;
        }
        if (path.equals("/media") && req[0].equals("POST")) {
            String origin = h.get("origin");
            if (origin != null && !origin.equals("http://" + host)) { reply(s, "403 Forbidden", "text/plain", new byte[0]); return; }
            s.setSoTimeout(30000);
            String error = hub.upload(s.getInetAddress().getHostAddress(), h.get("x-pin"), h.get("x-name"), h.get("content-length"), in);
            reply(s, error.isEmpty() ? "200 OK" : "400 Bad Request", "text/plain; charset=utf-8", error.getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (!req[0].equals("GET")) { reply(s, "405 Method Not Allowed", "text/plain", new byte[0]); return; }
        String file;
        switch (path) {
            case "/": file = "viewer.html"; break;
            case "/control": file = "control.html"; break;
            case "/join": file = "join.html"; break;
            case "/qr.js": file = "qr.js"; break;
            case "/player.js": file = "player.js"; break;
            case "/logo": {
                byte[] logo = hub.logo();
                if (logo == null) reply(s, "404 Not Found", "text/plain", new byte[0]);
                else reply(s, "200 OK", "image/png", logo);
                return;
            }
            default: reply(s, "404 Not Found", "text/plain", new byte[0]); return;
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (InputStream a = assets.open(file)) {
            byte[] buf = new byte[8192];
            for (int n; (n = a.read(buf)) > 0; ) b.write(buf, 0, n);
        }
        reply(s, "200 OK", file.endsWith(".js") ? "text/javascript; charset=utf-8" : "text/html; charset=utf-8", b.toByteArray());
    }

    private static void reply(Socket s, String status, String type, byte[] body) throws IOException {
        OutputStream o = s.getOutputStream();
        o.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        o.write(body);
        o.flush();
    }
}
