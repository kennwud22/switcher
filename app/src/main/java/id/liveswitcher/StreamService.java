package id.liveswitcher;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.camera2.CameraAccessException;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import id.liveswitcher.core.DeviceLink;
import id.liveswitcher.core.Discovery;
import id.liveswitcher.core.HttpServer;
import id.liveswitcher.core.Hub;
import id.liveswitcher.core.Quality;
import id.liveswitcher.core.Sink;

/** Menjaga siaran tetap hidup saat aplikasi di latar belakang, baik sebagai server maupun perangkat. */
public final class StreamService extends Service {
    static final String SERVER = "server", DEVICE = "device", VIDEO = "video", AUDIO = "audio", STOP = "stop";
    private static final int NOTE = 1;
    private static final String CHANNEL = "siaran";

    private static StreamService instance;
    /** Pesan yang bertahan walau layanan sudah berhenti. */
    static String error = "";

    /** null bila tidak sedang berjalan. Hanya dipakai dari thread utama. */
    static StreamService get() { return instance; }

    private final Handler main = new Handler(Looper.getMainLooper());
    private Hub hub;
    private HttpServer http;
    private Discovery discovery;
    private DeviceLink link;
    private Sink sink;
    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private ScreenCapture screen;
    private CameraCapture camera;
    private AudioCapture audio;
    private WifiManager.WifiLock wifi;
    private WifiManager.MulticastLock multicast;
    private PowerManager.WakeLock wake;
    private ProgramEncoder engine;
    private Mp4Output recording;
    private LiveOutput live;
    private FilePlayer player;
    private Quality applied = Quality.mid;
    private String pin = "";

    /** none | screen | back | front */
    String videoKind = "none";
    /** none | mic | internal */
    String audioKind = "none";

    boolean isServer() { return hub != null; }
    DeviceLink link() { return link; }
    String controlUrl() { return "http://127.0.0.1:" + http.port() + "/control#pin=" + pin; }
    byte[] preview() { return camera == null ? null : camera.last(); }
    boolean live() { return sink != null && sink.live(); }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Siaran berjalan", NotificationManager.IMPORTANCE_LOW));
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "liveswitcher:siaran");
        wake.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "liveswitcher");
        wifi.acquire();
        multicast = wm.createMulticastLock("liveswitcher");
        multicast.acquire();
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String a = i == null || i.getAction() == null ? STOP : i.getAction();
        if (a.equals(STOP)) { stopSelf(); return START_NOT_STICKY; }
        error = "";
        try {
            if (a.equals(SERVER) && sink == null) {
                foreground("none", "none");
                startServer();
            } else if (a.equals(DEVICE) && sink == null) {
                foreground("none", "none");
                startDevice(i);
            } else if (sink == null) {
                foreground("none", "none");
                stopSelf();
            } else if (a.equals(VIDEO)) {
                setVideo(i.getStringExtra("kind"), i);
            } else if (a.equals(AUDIO)) {
                setAudio(i.getStringExtra("kind"), i);
            }
        } catch (IOException | CameraAccessException | RuntimeException e) {
            // SecurityException dari izin/layar, kamera sibuk, dsb: tampilkan lalu rapikan
            error = e.getMessage() == null ? e.toString() : e.getMessage();
            if (sink == null) stopSelf();
            else { if (a.equals(VIDEO)) stopVideo(); if (a.equals(AUDIO)) stopAudio(); changed(); }
        }
        return START_NOT_STICKY;
    }

    // ---- mode ----

    private void startServer() throws IOException {
        SharedPreferences p = getSharedPreferences("app", MODE_PRIVATE);
        pin = p.getString("pin", "");
        if (pin.isEmpty()) {
            pin = String.format(Locale.ROOT, "%06d", new SecureRandom().nextInt(1000000));
            p.edit().putString("pin", pin).apply();
        }
        hub = new Hub(pin, Build.MODEL, getFilesDir(), new Hub.Events() {
            @Override public void localChanged() { main.post(StreamService.this::applyQuality); }
            @Override public void record(boolean start, boolean portrait) { main.post(() -> StreamService.this.record(start, portrait)); }
            @Override public void live(boolean start, boolean portrait) { main.post(() -> StreamService.this.live(start, portrait)); }
            @Override public void camera(String what, String value) { main.post(() -> cameraCommand(what, value)); }
            @Override public void media(String what, File file, boolean loop) { main.post(() -> StreamService.this.media(what, file, loop)); }
        });
        http = new HttpServer(8080, hub, name -> getAssets().open("web/" + name));
        sink = hub.localSink();
        try {
            discovery = new Discovery(http.port(), Build.MODEL);
        } catch (IOException e) {
            error = "Pencarian otomatis tidak aktif, perangkat perlu mengetik alamat server.";
        }
        main.post(this::refreshUrls);
        main.post(this::reportHealth);
    }

    /** Alamat bisa berubah saat pindah WiFi atau hotspot dinyalakan. */
    private void refreshUrls() {
        if (hub == null) return;
        List<String> u = new ArrayList<>();
        for (String ip : Discovery.localIps()) u.add("http://" + ip + ":" + http.port());
        hub.setUrls(u);
        main.postDelayed(this::refreshUrls, 3000);
    }

    private void startDevice(Intent i) {
        SharedPreferences p = getSharedPreferences("app", MODE_PRIVATE);
        String uuid = p.getString("uuid", "");
        if (uuid.isEmpty()) {
            uuid = UUID.randomUUID().toString();
            p.edit().putString("uuid", uuid).apply();
        }
        link = new DeviceLink(i.getStringExtra("host"), i.getIntExtra("port", 8080), i.getStringExtra("pin"), uuid,
                i.getStringExtra("name"), new DeviceLink.Events() {
            @Override public void changed() { main.post(StreamService.this::linkChanged); }
            @Override public void camera(String what, String value) { main.post(() -> cameraCommand(what, value)); }
        });
        sink = link;
        main.post(this::reportHealth);
    }

    private void linkChanged() {
        if (link == null) return;
        switch (link.state()) {
            case BAD_PIN: error = "PIN salah. Lihat PIN di HP server."; stopSelf(); break;
            case LOCKED: error = "Terlalu banyak percobaan PIN. Coba lagi dalam 1 menit."; stopSelf(); break;
            case FULL: error = "Server sudah penuh."; stopSelf(); break;
            case KICKED: error = "Operator server mengeluarkan perangkat ini."; stopSelf(); break;
            default: applyQuality();
        }
    }

    private void applyQuality() {
        if (sink == null) return;
        if (screen != null) screen.refresh();
        if (player != null) player.refresh();
        if (applied == sink.quality()) return;
        applied = sink.quality();
        if (camera != null) {
            camera.stop();
            camera = null;
            try {
                openCamera();
                sink.camera(camera.state());
            } catch (CameraAccessException | RuntimeException e) {
                cameraFailed(e.getMessage());
            }
        }
    }

    // ---- rekam dan siaran internet ----

    /** Dipakai bersama; bentuk dan kualitas mengikuti yang pertama dinyalakan. */
    private ProgramEncoder engine(boolean portrait) throws IOException {
        if (engine == null) {
            engine = new ProgramEncoder(hub, sink.quality(), portrait);
            hub.setTap(engine);
        }
        return engine;
    }

    /** Lepaskan satu tujuan; encoder ikut berhenti bila tidak ada tujuan lain. then dijalankan di latar belakang. */
    private Thread release(ProgramEncoder.Output o, Runnable then) {
        ProgramEncoder e = engine;
        boolean last = recording == null && live == null;
        if (last) {
            engine = null;
            hub.setTap(null);
        }
        Thread t = new Thread(() -> {
            if (e != null) {
                if (last) e.finish();
                else try { Thread.sleep(400); } catch (InterruptedException ignored) { } // sisa frame di encoder
                e.remove(o);
            }
            then.run();
        }, "pgm-release");
        t.start();
        return t;
    }

    private static String message(Exception e) { return e.getMessage() == null ? e.toString() : e.getMessage(); }

    private void record(boolean start, boolean portrait) {
        if (hub == null) return;
        Hub h = hub;
        if (!start) { stopRecording(); return; }
        if (recording != null) return;
        Mp4Output o = null;
        try {
            ProgramEncoder e = engine(portrait);
            o = recording = new Mp4Output(this, () -> main.post(this::stopRecording));
            h.setRecording(System.currentTimeMillis(), "");
            e.add(o);
        } catch (IOException | RuntimeException e) {
            recording = null;
            h.setRecording(0, message(e));
            release(o, () -> { });
        }
    }

    private Thread stopRecording() {
        Mp4Output o = recording;
        if (o == null || hub == null) return null;
        recording = null;
        Hub h = hub;
        return release(o, () -> h.setRecording(0, o.close()));
    }

    private void live(boolean start, boolean portrait) {
        if (hub == null) return;
        Hub h = hub;
        if (!start) { stopLive(""); return; }
        if (live != null) return;
        String[] t = h.liveTarget();
        LiveOutput[] o = new LiveOutput[1];
        o[0] = new LiveOutput(t[0], t[1], (state, note) -> main.post(() -> {
            if (live != o[0]) return;
            if (state.equals("failed")) stopLive(note);
            else h.setLive(state, note);
        }));
        try {
            ProgramEncoder e = engine(portrait);
            live = o[0];
            h.setLive("connecting", "");
            e.add(o[0]);
        } catch (IOException | RuntimeException e) {
            live = null;
            h.setLive("off", message(e));
            release(o[0], () -> { });
        }
    }

    private void stopLive(String note) {
        LiveOutput o = live;
        if (o == null) return;
        live = null;
        o.close();
        hub.setLive("off", note);
        release(o, () -> { });
    }

    // ---- galeri ----

    private void media(String what, File file, boolean loop) {
        if (hub == null) return;
        if (what.equals("play")) {
            if (player != null) player.stop();
            Hub h = hub;
            FilePlayer[] self = new FilePlayer[1];
            self[0] = new FilePlayer(file, loop, h.mediaSink(), new FilePlayer.Events() {
                @Override public void position(int at, int length, boolean paused) { if (player == null || player == self[0]) h.setMediaPosition(at, length, paused); }
                @Override public void failed(String why) { error = why; }
            });
            player = self[0];
            return;
        }
        if (player == null) return;
        switch (what) {
            case "pause": player.pause(true); break;
            case "resume": player.pause(false); break;
            case "loop": player.loop(loop); break;
            default:
                player.stop();
                player = null;
        }
    }

    // ---- kendali kamera dan kesehatan HP ----

    private void cameraCommand(String what, String value) {
        if (camera == null) return;
        try {
            switch (what) {
                case "facing":
                    if (value.equals(videoKind) || !value.matches("back|front")) return;
                    camera.stop();
                    camera = null;
                    videoKind = value;
                    openCamera();
                    break;
                case "zoom": camera.zoom(Integer.parseInt(value)); break;
                case "torch": camera.torch(value.equals("1")); break;
                default: return;
            }
            sink.camera(camera.state());
        } catch (CameraAccessException | RuntimeException e) {
            cameraFailed(e.getMessage());
        }
    }

    private void reportHealth() {
        if (sink == null) return;
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = -1, plugged = 0, temp = 0;
        if (b != null) {
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / Math.max(1, scale);
            plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0 ? 1 : 0;
            temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        }
        @SuppressWarnings("deprecation") int rssi = ((WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE)).getConnectionInfo().getRssi();
        if (rssi < -110) rssi = 0; // tidak tersambung WiFi, misalnya sedang menjadi hotspot
        sink.info(level + " " + plugged + " " + temp + " " + (rssi / 4 * 4)); // dibulatkan supaya panel tidak terus berubah
        main.postDelayed(this::reportHealth, 5000);
    }

    // ---- sumber ----

    private void setVideo(String kind, Intent i) throws CameraAccessException {
        if (kind.equals("screen")) {
            stopVideo();
            foreground(kind, audioKind);
            newProjection(i); // Android 14+: setiap mulai berbagi layar perlu izin baru
            screen = new ScreenCapture(this, projection, sink);
            videoKind = kind;
            if (audioKind.equals("internal")) { audio.stop(); audio = new AudioCapture(projection, sink); }
        } else {
            stopVideo();
            foreground(kind, audioKind);
            if (!kind.equals("none")) {
                videoKind = kind;
                openCamera();
            }
        }
        changed();
    }

    private void openCamera() throws CameraAccessException {
        camera = new CameraCapture(this, videoKind.equals("front"), sink, why -> main.post(() -> cameraFailed(why)));
    }

    private void cameraFailed(String why) {
        error = why == null ? "Kamera gagal." : why;
        stopVideo();
        changed();
    }

    private void setAudio(String kind, Intent i) {
        stopAudio();
        foreground(videoKind, kind);
        if (kind.equals("internal")) {
            if (projection == null) newProjection(i);
            audio = new AudioCapture(projection, sink);
        } else if (kind.equals("mic")) {
            audio = new AudioCapture(null, sink);
        }
        audioKind = kind;
        changed();
    }

    private void stopVideo() {
        if (screen != null) { screen.stop(); screen = null; }
        if (camera != null) { camera.stop(); camera = null; }
        videoKind = "none";
        dropProjectionIfUnused();
    }

    private void stopAudio() {
        if (audio != null) { audio.stop(); audio = null; }
        audioKind = "none";
        dropProjectionIfUnused();
    }

    private void newProjection(Intent i) {
        dropProjection();
        MediaProjectionManager m = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        @SuppressWarnings("deprecation") Intent data = i.getParcelableExtra("data");
        if (data == null) throw new IllegalStateException("Izin merekam layar belum diberikan.");
        MediaProjection p = m.getMediaProjection(i.getIntExtra("code", Activity.RESULT_CANCELED), data);
        projectionCallback = new MediaProjection.Callback() {
            @Override public void onStop() { // dihentikan dari panel notifikasi sistem
                if (projection != p) return;
                if (videoKind.equals("screen")) stopVideo();
                if (audioKind.equals("internal")) stopAudio();
                dropProjection();
                changed();
            }
        };
        p.registerCallback(projectionCallback, main);
        projection = p;
    }

    private void dropProjectionIfUnused() {
        if (screen == null && !audioKind.equals("internal")) dropProjection();
    }

    private void dropProjection() {
        MediaProjection p = projection;
        projection = null;
        if (p == null) return;
        p.unregisterCallback(projectionCallback);
        p.stop();
    }

    private void changed() {
        if (sink != null) sink.source(videoKind.equals("back") || videoKind.equals("front") ? "camera" : videoKind, audioKind);
        if (sink != null) sink.camera(camera == null ? "-" : camera.state());
        try {
            foreground(videoKind, audioKind);
        } catch (RuntimeException e) {
            // Android 14 menolak perubahan jenis dari latar belakang; jenis lama masih mencakup yang dipakai
        }
    }

    // ---- notifikasi ----

    /** Jenis layanan harus cocok dengan yang sedang dipakai, dan diset sebelum sumbernya dibuka. */
    private void foreground(String video, String audio) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, StreamService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        String what = video.equals("screen") ? "Layar HP ini sedang dibagikan" : !video.equals("none") ? "Kamera HP ini sedang dikirim"
                : !audio.equals("none") ? "Suara HP ini sedang dikirim" : "Berjalan di latar belakang";
        Notification n = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("LiveSwitcher")
                .setContentText(what).setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Hentikan", stop).build()).build();
        if (Build.VERSION.SDK_INT < 29) { startForeground(NOTE, n); return; }
        int t = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
        if (video.equals("screen") || audio.equals("internal")) t |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        if (Build.VERSION.SDK_INT >= 30) {
            if (video.equals("back") || video.equals("front")) t |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            if (audio.equals("mic")) t |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        startForeground(NOTE, n, t);
    }

    @Override public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (hub != null) {
            stopLive("");
            Thread t = stopRecording();
            try { if (t != null) t.join(4000); } catch (InterruptedException ignored) { } // filenya harus tertutup utuh
        }
        if (player != null) player.stop();
        stopVideo();
        stopAudio();
        dropProjection();
        if (link != null) link.stop();
        if (discovery != null) discovery.stop();
        if (http != null) http.stop();
        if (hub != null) hub.stop();
        link = null;
        hub = null;
        sink = null;
        multicast.release();
        wifi.release();
        wake.release();
        instance = null;
        super.onDestroy();
    }
}
