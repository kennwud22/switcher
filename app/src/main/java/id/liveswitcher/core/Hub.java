package id.liveswitcher.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/** Otak switcher: daftar sumber, apa yang tayang, dan penyaluran ke penonton. */
public final class Hub implements WsConn.Listener {
    public interface Events {
        /** Kualitas atau status tayang sumber milik server berubah. */
        void localChanged();
        void record(boolean start, boolean portrait);
    }

    /** Potret tayangan saat ini, untuk perekam. */
    public static final class Program {
        public String layout, text, textPos, logoPos;
        public int[] slots;
        /** Frame JPEG per posisi (dengan header), null bila kosong. */
        public byte[][] frames;
        /** null bila tidak ditampilkan. */
        public byte[] logo;
    }

    /** Menerima campuran suara setiap 20 ms selama merekam; null bila hening. */
    public interface AudioTap { void mixed(byte[] frame); }

    private static final byte LOGO = 9;
    private static final int MAX_LOGO = 1024 * 1024, MAX_TEXT = 100, MAX_GOP = 200;
    private static final int EMPTY = -1, LOCAL = 0, SLOTS = 4;
    private static final int MAX_FAILS = 8, MAX_DEVICES = 32;
    private static final long LOCK_MS = 60000, CONTROL_GAP_MS = 120;

    private static final class Source {
        final int id;
        final String uuid;
        String name, video = "none", audio = "none";
        boolean online, audioOn;
        int gain = 100;
        WsConn conn;
        byte[] last;
        long seq;
        /** Frame H.264 sejak keyframe terakhir; null bila sumber mengirim JPEG. */
        List<byte[]> gop;

        Source(int id, String uuid, String name) { this.id = id; this.uuid = uuid; this.name = name; }
    }

    private static final class Peer {
        String role = "";
        Source source;
        boolean wantsAudio, noH264;
        /** Sumber H.264 yang alirannya sedang utuh ke penonton ini. */
        final Set<Integer> flowing = new HashSet<>();
        final Map<Integer, long[]> sent = new HashMap<>(); // id -> {seq, waktu}
    }

    private static final class Fails { int n; long until; }

    private final Map<Integer, Source> sources = new TreeMap<>();
    private final Map<WsConn, Peer> peers = new HashMap<>();
    private final Map<String, Fails> fails = new HashMap<>();
    private final Source own;
    private final AudioMixer mixer;
    private final String pin;
    private final Events events;
    private final int[] slots = new int[SLOTS];
    private String layout = "full", trans = "cut", codec = "jpeg";
    private String text = "", textPos = "bottom", logoPos = "tr";
    private boolean textOn, logoOn;
    private byte[] logo;
    private int logoVersion;
    private long recordingSince;
    private String recordNote = "";
    private volatile AudioTap tap;
    private final File dir;
    private Quality quality = Quality.mid;
    private boolean locked;
    private volatile List<String> urls = new ArrayList<>();
    private volatile boolean running = true;

    public Hub(String pin, String serverName, File dir, Events events) {
        this.pin = pin;
        this.dir = dir;
        this.events = events;
        Arrays.fill(slots, EMPTY);
        load();
        own = new Source(LOCAL, "", serverName);
        sources.put(LOCAL, own);
        mixer = new AudioMixer(f -> {
            AudioTap t = tap;
            if (t != null) t.mixed(f);
            sendMixed(f);
        });
        Thread t = new Thread(this::tickLoop, "hub-tick");
        t.setDaemon(true);
        t.start();
    }

    public void setUrls(List<String> u) {
        if (u.equals(urls)) return;
        urls = u;
        synchronized (this) { broadcastState(); }
    }

    public synchronized void stop() {
        running = false;
        mixer.stop();
        for (WsConn c : new ArrayList<>(peers.keySet())) c.close();
        peers.clear();
    }

    // ---- pengaturan yang diingat ----

    private void load() {
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(new File(dir, "switcher.properties"))) {
            p.load(in);
        } catch (IOException e) {
            return; // pertama kali dijalankan
        }
        quality = Quality.of(p.getProperty("quality", "mid"));
        codec = p.getProperty("codec", codec);
        trans = p.getProperty("trans", trans);
        text = p.getProperty("text", text);
        textPos = p.getProperty("textPos", textPos);
        logoPos = p.getProperty("logoPos", logoPos);
        try {
            logo = Files.readAllBytes(new File(dir, "logo.png").toPath());
            logoVersion = 1;
        } catch (IOException ignored) {
            // belum ada logo
        }
    }

    private void save() {
        Properties p = new Properties();
        p.setProperty("quality", quality.name());
        p.setProperty("codec", codec);
        p.setProperty("trans", trans);
        p.setProperty("text", text);
        p.setProperty("textPos", textPos);
        p.setProperty("logoPos", logoPos);
        try (FileOutputStream out = new FileOutputStream(new File(dir, "switcher.properties"))) {
            p.store(out, null);
        } catch (IOException ignored) {
            // hanya kenyamanan: siaran tetap jalan dengan pengaturan sekarang
        }
    }

    synchronized byte[] logo() { return logo; }

    private void setLogo(byte[] b) {
        logo = Arrays.copyOfRange(b, 1, b.length);
        logoVersion++;
        logoOn = true;
        try {
            Files.write(new File(dir, "logo.png").toPath(), logo);
        } catch (IOException ignored) {
            // tetap dipakai untuk siaran ini
        }
        broadcastState();
    }

    // ---- perekam ----

    /** since 0 = tidak merekam. note tampil di panel. */
    public void setRecording(long since, String note, AudioTap t) {
        tap = t;
        synchronized (this) {
            recordingSince = since;
            recordNote = note;
            retell();
            broadcastState();
        }
        events.localChanged();
    }

    public synchronized Program program() {
        Program p = new Program();
        p.layout = layout;
        p.slots = Arrays.copyOf(slots, slotCount());
        p.frames = new byte[p.slots.length][];
        for (int i = 0; i < p.slots.length; i++) {
            Source s = sources.get(p.slots[i]);
            if (s != null) p.frames[i] = s.last;
        }
        p.text = textOn ? text : "";
        p.textPos = textPos;
        p.logo = logoOn ? logo : null;
        p.logoPos = logoPos;
        return p;
    }

    /** H.264 hanya untuk sumber yang tayang; gambar mini, perekam, dan browser lama memakai JPEG. */
    private boolean h264(int id) {
        return codec.equals("h264") && recordingSince == 0 && !viewerLacksH264() && visible(id);
    }

    private boolean viewerLacksH264() {
        for (Peer p : peers.values()) if (p.noH264) return true;
        return false;
    }

    private void retell() { for (Source s : sources.values()) tell(s); }

    public synchronized int deviceCount() {
        int n = 0;
        for (Source s : sources.values()) if (s.id != LOCAL && s.online) n++;
        return n;
    }

    public synchronized int viewerCount() {
        int n = 0;
        for (Peer p : peers.values()) if (p.role.equals("viewer")) n++;
        return n;
    }

    // ---- koneksi ----

    synchronized void opened(WsConn c) { peers.put(c, new Peer()); }

    synchronized boolean ready(WsConn c) {
        Peer p = peers.get(c);
        return p != null && !p.role.isEmpty();
    }

    @Override public synchronized void onClose(WsConn c) {
        Peer p = peers.remove(c);
        if (p == null) return;
        if (p.source != null && p.source.conn == c) {
            Source s = p.source;
            s.conn = null;
            s.online = false;
            s.video = s.audio = "none";
            s.last = null;
            s.gop = null;
        }
        if (p.noH264) { retell(); events.localChanged(); }
        if (!p.role.isEmpty()) broadcastState();
    }

    @Override public void onText(WsConn c, String msg) {
        try {
            boolean local;
            synchronized (this) {
                Peer p = peers.get(c);
                if (p == null) return;
                if (p.role.isEmpty()) { hello(c, p, msg); return; }
                local = handle(c, p, msg.split(" ", -1));
            }
            if (local) events.localChanged();
        } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
            // perintah tidak dikenal atau rusak: abaikan
        }
    }

    private void hello(WsConn c, Peer p, String msg) {
        String[] a = msg.split(" ", -1);
        if (!a[0].equals("hello") || a.length < 3) { c.close(); return; }
        String role = a[1];
        boolean needPin = !role.equals("viewer") || locked;
        if (needPin) {
            Fails f = fails.get(c.ip());
            long now = System.currentTimeMillis();
            if (f != null && f.until > now) { c.sendTextAndClose("err lock"); return; }
            if (!pin.equals(a[2])) {
                if (a[2].length() > 1) {
                    if (f == null) fails.put(c.ip(), f = new Fails());
                    if (++f.n >= MAX_FAILS) { f.n = 0; f.until = now + LOCK_MS; }
                }
                c.sendTextAndClose("err pin");
                return;
            }
            fails.remove(c.ip());
        }
        switch (role) {
            case "viewer":
            case "control":
                p.role = role;
                c.sendText("ok");
                broadcastState();
                for (Source s : sources.values()) if (wants(p, s.id)) sendCurrent(c, p, s);
                break;
            case "device":
                Source s = join(a[3], decode(a[4]));
                if (s == null) { c.sendTextAndClose("err full"); return; }
                p.role = role;
                if (s.conn != null) s.conn.close(); // koneksi lama dari perangkat yang sama
                s.conn = c;
                s.online = true;
                p.source = s;
                c.sendText("ok " + s.id);
                tell(s);
                broadcastState();
                break;
            default:
                c.close();
        }
    }

    private static String decode(String s) {
        String n = decodeText(s);
        return n.isEmpty() ? "Tanpa nama" : n.substring(0, Math.min(40, n.length()));
    }

    private static String decodeText(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8").trim();
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Perangkat yang tersambung ulang mendapat nomor yang sama. */
    private Source join(String uuid, String name) {
        for (Source s : sources.values()) if (s.id != LOCAL && s.uuid.equals(uuid)) { s.name = name; return s; }
        for (int id = 1; id <= MAX_DEVICES; id++) {
            if (!sources.containsKey(id)) {
                Source s = new Source(id, uuid, name);
                sources.put(id, s);
                return s;
            }
        }
        return null;
    }

    /** @return true bila sumber lokal perlu diberi tahu */
    private boolean handle(WsConn c, Peer p, String[] a) {
        if (p.role.equals("device")) {
            if (a[0].equals("src")) setSource(p.source, a[1], a[2]);
            return false;
        }
        if (p.role.equals("viewer")) {
            if (a[0].equals("audio")) {
                p.wantsAudio = a[1].equals("1");
                broadcastState();
            }
            if (a[0].equals("caps") && a[1].equals("0")) {
                p.noH264 = true;
                retell();
                broadcastState();
                return true;
            }
            return false;
        }
        switch (a[0]) {
            case "slot": setSlot(Integer.parseInt(a[1]), Integer.parseInt(a[2])); break;
            case "layout":
                if (!Arrays.asList("full", "pip", "split", "grid").contains(a[1])) return false;
                layout = a[1];
                break;
            case "trans": trans = a[1].equals("fade") ? "fade" : "cut"; break;
            case "quality": quality = Quality.of(a[1]); break;
            case "codec": codec = a[1].equals("h264") ? "h264" : "jpeg"; break;
            case "text": {
                String t = decodeText(a[1]);
                text = t.substring(0, Math.min(MAX_TEXT, t.length()));
                break;
            }
            case "texton": textOn = a[1].equals("1"); break;
            case "textpos": textPos = a[1].equals("top") ? "top" : "bottom"; break;
            case "logoon": logoOn = a[1].equals("1") && logo != null; break;
            case "logopos":
                if (!a[1].matches("[tb][lr]")) return false;
                logoPos = a[1];
                break;
            case "rec": {
                boolean start = a[1].equals("1");
                if (start == (recordingSince == 0)) events.record(start, a.length > 2 && a[2].equals("portrait"));
                return false;
            }
            case "audio": {
                Source s = sources.get(Integer.parseInt(a[1]));
                if (s == null) return false;
                s.audioOn = a[2].equals("1");
                mixer.set(s.id, s.audioOn, s.gain / 100f);
                break;
            }
            case "gain": {
                Source s = sources.get(Integer.parseInt(a[1]));
                if (s == null) return false;
                s.gain = Math.max(0, Math.min(200, Integer.parseInt(a[2])));
                mixer.set(s.id, s.audioOn, s.gain / 100f);
                break;
            }
            case "lock":
                locked = a[1].equals("1");
                if (locked) // penonton yang sudah masuk tanpa PIN harus masuk ulang
                    for (Map.Entry<WsConn, Peer> e : new ArrayList<>(peers.entrySet()))
                        if (e.getValue().role.equals("viewer")) e.getKey().close();
                break;
            case "kick": {
                int id = Integer.parseInt(a[1]);
                Source s = sources.get(id);
                if (s == null || id == LOCAL) return false;
                sources.remove(id);
                mixer.remove(id);
                for (int i = 0; i < SLOTS; i++) if (slots[i] == id) slots[i] = EMPTY;
                if (s.conn != null) s.conn.sendTextAndClose("kick");
                break;
            }
            default: return false;
        }
        if (Arrays.asList("quality", "codec", "trans", "text", "textpos", "logopos").contains(a[0])) save();
        retell();
        broadcastState();
        // gambar terakhir segera dikirim agar pergantian terasa seketika, juga untuk layar yang diam
        for (Map.Entry<WsConn, Peer> e : peers.entrySet())
            if (e.getValue().role.equals("viewer"))
                for (Source s : sources.values()) {
                    if (visible(s.id)) sendCurrent(e.getKey(), e.getValue(), s);
                    else if (e.getValue().flowing.remove(s.id)) e.getKey().endStream(s.id);
                }
        return true;
    }

    private void setSlot(int slot, int id) {
        if (slot < 0 || slot >= SLOTS || (id != EMPTY && !sources.containsKey(id))) return;
        if (id != EMPTY) for (int i = 0; i < SLOTS; i++) if (i != slot && slots[i] == id) slots[i] = slots[slot];
        slots[slot] = id;
    }

    private int slotCount() {
        return layout.equals("full") ? 1 : layout.equals("grid") ? 4 : 2;
    }

    /** Ada sumber yang aktif di mixer dan sedang mengirim suara. */
    private boolean soundOn() {
        for (Source s : sources.values()) if (s.audioOn && !s.audio.equals("none")) return true;
        return false;
    }

    private int listenerCount() {
        int n = 0;
        for (Peer p : peers.values()) if (p.wantsAudio) n++;
        return n;
    }

    private boolean visible(int id) {
        for (int i = 0; i < slotCount(); i++) if (slots[i] == id) return true;
        return false;
    }

    private void tell(Source s) {
        if (s.conn != null) s.conn.sendText("set " + quality + " " + (visible(s.id) ? 1 : 0) + " " + (s.audioOn ? 1 : 0)
                + (h264(s.id) ? " h264" : " jpeg"));
    }

    private void setSource(Source s, String video, String audio) {
        if (!video.matches("none|screen|camera") || !audio.matches("none|mic|internal")) return;
        if (s == own && audio.equals("none") != s.audio.equals("none")) {
            // operator sendiri yang memilih suara HP server, jadi langsung disuarakan
            s.audioOn = !audio.equals("none");
            mixer.set(s.id, s.audioOn, s.gain / 100f);
        }
        s.video = video;
        s.audio = audio;
        if (video.equals("none")) { s.last = null; s.gop = null; }
        broadcastState();
    }

    // ---- media ----

    @Override public void onBinary(WsConn c, byte[] b) {
        Source s;
        synchronized (this) {
            Peer p = peers.get(c);
            if (p != null && p.role.equals("control") && b.length > 9 && b.length < MAX_LOGO && b[0] == LOGO
                    && (b[1] & 255) == 0x89 && b[2] == 'P' && b[3] == 'N' && b[4] == 'G') { setLogo(b); return; }
            if (p == null || p.source == null || p.source.conn != c) return;
            s = p.source;
        }
        media(s, b);
    }

    private void media(Source s, byte[] b) {
        if (b.length <= Sink.HEADER + 2) return;
        if (b[0] == Sink.AUDIO) {
            if (b.length <= Sink.HEADER + Sink.SAMPLE_RATE) mixer.push(s.id, b);
        } else if (b[0] == Sink.VIDEO && (b[4] & 255) == 0xFF && (b[5] & 255) == 0xD8) {
            b[1] = (byte) s.id;
            synchronized (this) {
                if (s.video.equals("none") || sources.get(s.id) != s) return;
                if (s.gop != null) {
                    s.gop = null;
                    for (Peer p : peers.values()) p.flowing.remove(s.id);
                }
                s.last = b;
                s.seq++;
                long now = System.currentTimeMillis();
                for (Map.Entry<WsConn, Peer> e : peers.entrySet()) {
                    Peer p = e.getValue();
                    if (!wants(p, s.id)) continue;
                    if (p.role.equals("control")) {
                        long[] t = p.sent.get(s.id);
                        if (t != null && now - t[1] < CONTROL_GAP_MS) continue; // disusulkan oleh tick()
                    }
                    send(e.getKey(), p, s);
                }
            }
        } else if (b[0] == Sink.STREAM && b.length > Sink.STREAM_HEADER + 4) {
            b[1] = (byte) s.id;
            synchronized (this) { stream(s, b); }
        }
    }

    private void stream(Source s, byte[] b) {
        if (s.video.equals("none") || sources.get(s.id) != s) return;
        boolean key = b[3] == 1;
        if (key) { s.gop = new ArrayList<>(); s.last = null; }
        if (s.gop == null) return;
        if (s.gop.size() >= MAX_GOP) { // encoder tidak mengirim keyframe: jangan habiskan memori
            s.gop.clear();
            return;
        }
        if (!key && s.gop.isEmpty()) return;
        s.gop.add(b);
        for (Map.Entry<WsConn, Peer> e : peers.entrySet()) {
            Peer p = e.getValue();
            if (!wants(p, s.id)) continue;
            if (key || p.flowing.contains(s.id)) {
                if (e.getKey().sendStream(s.id, b, key)) p.flowing.add(s.id);
                else p.flowing.remove(s.id); // disusulkan oleh tick() setelah jaringannya lega
            }
        }
    }

    /** Kirim keadaan terbaru sumber: frame JPEG terakhir, atau H.264 mulai dari keyframe terakhir. */
    private static void sendCurrent(WsConn c, Peer p, Source s) {
        if (s.gop != null) {
            if (p.flowing.contains(s.id) || s.gop.isEmpty()) return;
            boolean ok = true;
            for (int i = 0; ok && i < s.gop.size(); i++) ok = c.sendStream(s.id, s.gop.get(i), i == 0);
            if (ok) p.flowing.add(s.id);
        } else if (s.last != null && !upToDate(p, s)) send(c, p, s);
    }

    private boolean wants(Peer p, int id) {
        return p.role.equals("control") || (p.role.equals("viewer") && visible(id));
    }

    private static boolean upToDate(Peer p, Source s) {
        long[] t = p.sent.get(s.id);
        return t != null && t[0] == s.seq;
    }

    private static void send(WsConn c, Peer p, Source s) {
        p.sent.put(s.id, new long[]{s.seq, System.currentTimeMillis()});
        c.sendVideo(s.id, s.last);
    }

    private synchronized void sendMixed(byte[] f) {
        if (f == null) return;
        for (Map.Entry<WsConn, Peer> e : peers.entrySet()) if (e.getValue().wantsAudio) e.getKey().sendAudio(f);
    }

    private void tickLoop() {
        while (running) {
            try { Thread.sleep(150); } catch (InterruptedException e) { return; }
            tick();
        }
    }

    private synchronized void tick() {
        StringBuilder lv = new StringBuilder("{\"levels\":{");
        String sep = "";
        for (Source s : sources.values()) {
            if (s.audio.equals("none")) continue;
            lv.append(sep).append('"').append(s.id).append("\":").append(mixer.takeLevel(s.id));
            sep = ",";
        }
        lv.append("}}");
        for (Map.Entry<WsConn, Peer> e : peers.entrySet()) {
            Peer p = e.getValue();
            boolean control = p.role.equals("control");
            if (control) e.getKey().sendText(lv.toString());
            for (Source s : sources.values())
                if (wants(p, s.id) && (control || s.gop != null) && (s.gop == null || e.getKey().videoIdle())) sendCurrent(e.getKey(), p, s);
        }
    }

    // ---- status ----

    private void broadcastState() {
        String full = state(true), pub = state(false);
        for (Map.Entry<WsConn, Peer> e : peers.entrySet()) {
            String r = e.getValue().role;
            if (r.equals("control")) e.getKey().sendText(full);
            else if (r.equals("viewer")) e.getKey().sendText(pub);
        }
    }

    /** Penonton hanya menerima yang perlu mereka lihat; nama sumber lain dan PIN tidak ikut. */
    private String state(boolean control) {
        StringBuilder b = new StringBuilder("{\"layout\":\"").append(layout).append("\",\"trans\":\"").append(trans)
                .append("\",\"slots\":").append(Arrays.toString(Arrays.copyOf(slots, slotCount())))
                .append(",\"sources\":[");
        String sep = "";
        for (Source s : sources.values()) {
            if (!control && !visible(s.id)) continue;
            b.append(sep).append("{\"id\":").append(s.id).append(",\"video\":\"").append(s.video).append('"');
            if (control) b.append(",\"name\":").append(quote(s.name)).append(",\"audio\":\"").append(s.audio)
                    .append("\",\"online\":").append(s.online || s.id == LOCAL).append(",\"on\":").append(s.audioOn)
                    .append(",\"gain\":").append(s.gain);
            b.append('}');
            sep = ",";
        }
        b.append("],\"sound\":").append(soundOn())
                .append(",\"text\":").append(quote(control || textOn ? text : "")).append(",\"textOn\":").append(textOn)
                .append(",\"textPos\":\"").append(textPos).append("\",\"logo\":").append(control || logoOn ? logoVersion : 0)
                .append(",\"logoOn\":").append(logoOn).append(",\"logoPos\":\"").append(logoPos).append('"');
        if (control) {
            b.append(",\"quality\":\"").append(quality).append("\",\"lock\":").append(locked)
                    .append(",\"codec\":\"").append(codec).append("\",\"noH264\":").append(viewerLacksH264())
                    .append(",\"rec\":").append(recordingSince == 0 ? 0 : Math.max(1, System.currentTimeMillis() - recordingSince))
                    .append(",\"recNote\":").append(quote(recordNote)).append(",\"viewers\":").append(viewerCount()).append(",\"listeners\":").append(listenerCount()).append(",\"pin\":").append(quote(pin)).append(",\"urls\":[");
            sep = "";
            for (String u : urls) { b.append(sep).append(quote(u)); sep = ","; }
            b.append(']');
        }
        return b.append('}').toString();
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray()) {
            if (ch == '"' || ch == '\\') b.append('\\').append(ch);
            else if (ch < 32 || ch == 0x2028 || ch == 0x2029) b.append(String.format("\\u%04x", (int) ch));
            else b.append(ch);
        }
        return b.append('"').toString();
    }

    // ---- sumber milik HP server ----

    private final Sink local = new Sink() {
        @Override public boolean videoReady() { return true; }
        @Override public void video(byte[] f) { media(own, f); }
        @Override public void audio(byte[] f) { media(own, f); }
        @Override public boolean stream(byte[] f) { media(own, f); return true; }
        @Override public boolean h264() { synchronized (Hub.this) { return Hub.this.h264(LOCAL); } }
        @Override public Quality quality() { synchronized (Hub.this) { return quality; } }
        @Override public boolean live() { synchronized (Hub.this) { return visible(LOCAL); } }
        @Override public void source(String v, String a) {
            synchronized (Hub.this) { setSource(own, v, a); }
        }
    };

    public Sink localSink() { return local; }
}
