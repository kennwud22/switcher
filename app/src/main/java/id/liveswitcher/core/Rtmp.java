package id.liveswitcher.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Satu sesi siaran RTMP/RTMPS sebagai pengirim (AMF0, tag FLV). */
final class Rtmp {
    /** Ditolak server: mengulang dengan data yang sama tidak ada gunanya. */
    static final class Rejected extends IOException {
        private static final long serialVersionUID = 1L;
        Rejected(String m) { super(m); }
    }

    private static final int CHUNK = 4096, TIMEOUT = 10000, MAX_MESSAGE = 1 << 20;
    private static final int CS_CONTROL = 2, CS_COMMAND = 3, CS_AUDIO = 4, CS_VIDEO = 6;
    private static final int T_CHUNK = 1, T_ACK = 3, T_USER = 4, T_WINDOW = 5, T_AUDIO = 8, T_VIDEO = 9, T_DATA = 18, T_COMMAND = 20;

    private static final class In { int time, length, type, stream; boolean extended; ByteArrayOutputStream body = new ByteArrayOutputStream(); }

    private final Socket socket;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final Map<Integer, In> incoming = new HashMap<>();
    private int inChunk = 128, window = 2500000, streamId;
    private long received, acked;
    private volatile String closedWhy;

    /** Menyambung sampai server siap menerima siaran. */
    Rtmp(String url, String key) throws IOException {
        URI u;
        try {
            u = new URI(url.trim());
        } catch (URISyntaxException e) {
            throw new Rejected("Alamat siaran tidak benar.");
        }
        boolean tls = "rtmps".equalsIgnoreCase(u.getScheme());
        if (u.getHost() == null || u.getPath() == null || (!tls && !"rtmp".equalsIgnoreCase(u.getScheme())))
            throw new Rejected("Alamat siaran harus diawali rtmp:// atau rtmps://.");
        String app = u.getPath().replaceAll("^/+|/+$", "") + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
        int port = u.getPort() > 0 ? u.getPort() : tls ? 443 : 1935;
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(u.getHost(), port), TIMEOUT);
            s.setTcpNoDelay(true);
            if (tls) {
                SSLSocket t = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(s, u.getHost(), port, true);
                SSLParameters p = t.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS"); // cocokkan sertifikat dengan nama server
                t.setSSLParameters(p);
                s = t;
            }
            s.setSoTimeout(TIMEOUT);
            socket = s;
            in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
            out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 65536));
            handshake();
            open(app, u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + "/" + app, key.trim());
        } catch (IOException | RuntimeException e) {
            s.close();
            throw e;
        }
        socket.setSoTimeout(0);
        Thread r = new Thread(() -> {
            try {
                while (true) reply(readMessage());
            } catch (IOException e) {
                close(e instanceof Rejected ? e.getMessage() : "Server siaran memutus sambungan. Cek kunci siaran dan internet.");
            }
        }, "rtmp-read");
        r.setDaemon(true);
        r.start();
    }

    boolean open() { return closedWhy == null; }
    String why() { return closedWhy; }

    void close(String why) {
        if (closedWhy == null) closedWhy = why;
        try { socket.close(); } catch (IOException ignored) { }
    }

    private void handshake() throws IOException {
        byte[] c1 = new byte[1536], s1 = new byte[1536];
        ThreadLocalRandom.current().nextBytes(c1);
        for (int i = 0; i < 8; i++) c1[i] = 0;
        out.write(3);
        out.write(c1);
        out.flush();
        if (in.readUnsignedByte() != 3) throw new IOException("Server ini bukan RTMP.");
        in.readFully(s1);
        in.readFully(new byte[1536]);
        out.write(s1);
        out.flush();
    }

    private void open(String app, String tcUrl, String key) throws IOException {
        write(CS_CONTROL, T_CHUNK, 0, 0, new byte[]{0, 0, CHUNK >> 8, (byte) CHUNK});
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("app", app);
        o.put("type", "nonprivate");
        o.put("flashVer", "FMLE/3.0 (compatible; LiveSwitcher)");
        o.put("tcUrl", tcUrl);
        command(0, "connect", 1d, o);
        await(1);
        command(0, "releaseStream", 2d, null, key);
        command(0, "FCPublish", 3d, null, key);
        command(0, "createStream", 4d, null);
        List<Object> r = await(4);
        streamId = r.size() > 3 && r.get(3) instanceof Double ? ((Double) r.get(3)).intValue() : 1;
        command(streamId, "publish", 5d, null, key, "live");
        while (true) {
            List<Object> m = reply(readMessage());
            if (m != null && "onStatus".equals(m.get(0))) return; // status gagal sudah dilempar oleh reply()
        }
    }

    private List<Object> await(int tx) throws IOException {
        while (true) {
            List<Object> m = reply(readMessage());
            if (m == null || m.size() < 2 || !Double.valueOf(tx).equals(m.get(1))) continue;
            if ("_result".equals(m.get(0))) return m;
            if ("_error".equals(m.get(0))) throw new Rejected("Server menolak: " + describe(m));
        }
    }

    private static String describe(List<Object> m) {
        for (Object o : m) if (o instanceof Map) {
            Object d = ((Map<?, ?>) o).get("description"), c = ((Map<?, ?>) o).get("code");
            if (d != null && !d.toString().isEmpty()) return d.toString();
            if (c != null) return c.toString();
        }
        return "tanpa keterangan";
    }

    // ---- kirim ----

    void meta(int w, int h, int fps, int videoBits, int audioBits) throws IOException {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("width", (double) w);
        o.put("height", (double) h);
        o.put("framerate", (double) fps);
        o.put("videocodecid", 7d);
        o.put("videodatarate", videoBits / 1000d);
        o.put("audiocodecid", 10d);
        o.put("audiodatarate", audioBits / 1000d);
        o.put("audiosamplerate", (double) Sink.SAMPLE_RATE);
        write(CS_COMMAND, T_DATA, streamId, 0, amf("@setDataFrame", "onMetaData", o));
        out.flush();
    }

    /** config: avcC; selain itu NAL dengan awalan panjang 4 byte. */
    void video(int ms, boolean key, boolean config, byte[] d) throws IOException {
        byte[] b = new byte[5 + d.length];
        b[0] = (byte) (key || config ? 0x17 : 0x27);
        b[1] = (byte) (config ? 0 : 1);
        System.arraycopy(d, 0, b, 5, d.length);
        write(CS_VIDEO, T_VIDEO, streamId, ms, b);
        out.flush();
    }

    void audio(int ms, boolean config, byte[] d) throws IOException {
        byte[] b = new byte[2 + d.length];
        b[0] = (byte) 0xAF;
        b[1] = (byte) (config ? 0 : 1);
        System.arraycopy(d, 0, b, 2, d.length);
        write(CS_AUDIO, T_AUDIO, streamId, ms, b);
        out.flush();
    }

    private void command(int stream, Object... v) throws IOException {
        System.out.println("-> "+v[0]);
        write(CS_COMMAND, T_COMMAND, stream, 0, amf(v));
        out.flush();
    }

    private void write(int cs, int type, int stream, int ms, byte[] b) throws IOException {
        synchronized (out) {
            boolean ext = ms >= 0xFFFFFF;
            out.write(cs);
            put24(ext ? 0xFFFFFF : ms);
            put24(b.length);
            out.write(type);
            out.writeInt(Integer.reverseBytes(stream));
            if (ext) out.writeInt(ms);
            for (int at = 0; at < b.length; at += CHUNK) {
                if (at > 0) {
                    out.write(0xC0 | cs);
                    if (ext) out.writeInt(ms);
                }
                out.write(b, at, Math.min(CHUNK, b.length - at));
                // ukuran potongan baru berlaku setelah pesan pertama, yang selalu lebih kecil dari 128 byte
            }
        }
    }

    private void put24(int v) throws IOException {
        out.write(v >> 16);
        out.write(v >> 8);
        out.write(v);
    }

    // ---- terima ----

    private static final class Message { int type; byte[] body; }

    private Message readMessage() throws IOException {
        while (true) {
            int b = in.readUnsignedByte(), fmt = b >> 6, cs = b & 63;
            long n = 1;
            if (cs == 0) { cs = 64 + in.readUnsignedByte(); n++; }
            else if (cs == 1) { cs = 64 + in.readUnsignedByte() + 256 * in.readUnsignedByte(); n += 2; }
            In m = incoming.computeIfAbsent(cs, k -> new In());
            if (fmt < 3) {
                m.time = get24();
                m.extended = m.time == 0xFFFFFF;
                n += 3;
                if (fmt < 2) { m.length = get24(); m.type = in.readUnsignedByte(); n += 4; }
                if (fmt < 1) { m.stream = Integer.reverseBytes(in.readInt()); n += 4; }
            }
            if (m.extended) { in.readInt(); n += 4; }
            if (m.length > MAX_MESSAGE) throw new IOException("Pesan server terlalu besar.");
            byte[] part = new byte[Math.min(inChunk, m.length - m.body.size())];
            in.readFully(part);
            m.body.write(part, 0, part.length);
            received += n + part.length;
            if (received - acked > window / 2) {
                acked = received;
                write(CS_CONTROL, T_ACK, 0, 0, int32((int) received));
                out.flush();
            }
            if (m.body.size() < m.length) continue;
            Message r = new Message();
            r.type = m.type;
            r.body = m.body.toByteArray();
            m.body.reset();
            return r;
        }
    }

    private int get24() throws IOException { return in.readUnsignedByte() << 16 | in.readUnsignedShort(); }

    private static byte[] int32(int v) { return new byte[]{(byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v}; }

    private static int int32(byte[] b, int at) {
        return b.length < at + 4 ? 0 : (b[at] & 255) << 24 | (b[at + 1] & 255) << 16 | (b[at + 2] & 255) << 8 | (b[at + 3] & 255);
    }

    /** @return isi perintah AMF, atau null untuk pesan lain */
    private List<Object> reply(Message m) throws IOException {
        if (m.type == T_CHUNK) inChunk = Math.max(1, int32(m.body, 0) & 0x7FFFFFFF);
        else if (m.type == T_WINDOW) window = Math.max(1000, int32(m.body, 0));
        else if (m.type == T_USER && m.body.length >= 6 && m.body[1] == 6) { // ping -> pong
            byte[] p = m.body.clone();
            p[1] = 7;
            write(CS_CONTROL, T_USER, 0, 0, p);
            out.flush();
        }
        System.out.println("<- jenis "+m.type+" "+m.body.length);
        if (m.type != T_COMMAND) return null;
        List<Object> v = parse(m.body);System.out.println("   "+v);
        if (v.isEmpty()) return null;
        if ("onStatus".equals(v.get(0))) for (Object o : v) if (o instanceof Map) {
            Object level = ((Map<?, ?>) o).get("level");
            String code = String.valueOf(((Map<?, ?>) o).get("code"));
            if ("error".equals(level) || code.contains("BadName") || code.contains("Denied")) throw new Rejected("Server menolak siaran: " + describe(v));
        }
        return v;
    }

    // ---- AMF0 ----

    private static byte[] amf(Object... v) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream o = new DataOutputStream(b);
        for (Object x : v) amf(o, x);
        return b.toByteArray();
    }

    private static void amf(DataOutputStream o, Object x) throws IOException {
        if (x == null) o.write(5);
        else if (x instanceof Double) { o.write(0); o.writeDouble((Double) x); }
        else if (x instanceof String) { o.write(2); text(o, (String) x); }
        else {
            o.write(3);
            for (Map.Entry<?, ?> e : ((Map<?, ?>) x).entrySet()) { text(o, (String) e.getKey()); amf(o, e.getValue()); }
            o.writeShort(0);
            o.write(9);
        }
    }

    private static void text(DataOutputStream o, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        o.writeShort(b.length);
        o.write(b);
    }

    private static List<Object> parse(byte[] b) {
        List<Object> r = new ArrayList<>();
        DataInputStream d = new DataInputStream(new java.io.ByteArrayInputStream(b));
        try {
            while (d.available() > 0) r.add(value(d, 0));
        } catch (IOException e) {
            // jenis data yang tidak dikenal: pakai yang sudah terbaca
        }
        return r;
    }

    private static Object value(DataInputStream d, int depth) throws IOException {
        int t = d.readUnsignedByte();
        if (depth > 8) throw new IOException("terlalu dalam");
        switch (t) {
            case 0: return d.readDouble();
            case 1: return d.readBoolean();
            case 2: return string(d);
            case 8: d.readInt(); // daftar berkunci: isinya sama dengan objek
            // fall through
            case 3: {
                Map<String, Object> m = new LinkedHashMap<>();
                while (true) {
                    String k = string(d);
                    if (k.isEmpty()) { d.readUnsignedByte(); return m; }
                    m.put(k, value(d, depth + 1));
                }
            }
            case 5: case 6: return null;
            default: throw new IOException("jenis AMF " + t);
        }
    }

    private static String string(DataInputStream d) throws IOException {
        byte[] b = new byte[d.readUnsignedShort()];
        d.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

}
