package id.liveswitcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

import id.liveswitcher.core.DeviceLink;
import id.liveswitcher.core.Discovery;
import id.liveswitcher.core.Sink;

/** Satu layar untuk tiga keadaan: pilih mode, server (switcher), dan perangkat (pengirim). */
public final class MainActivity extends Activity {
    private static final int BG = 0xFF15171A, PANEL = 0xFF2B3036, TEXT = 0xFFECEFF1, DIM = 0xFFA8B0B8,
            AIR = 0xFFE5322D, AMBER = 0xFFF2B134, DARK = 0xFF1A1300, ERR = 0xFFFF8A80;
    private static final int REQ_PROJECTION = 1, REQ_PERMISSION = 2, REQ_FILE = 3;
    private static final String[][] VIDEOS = {{"none", "Tidak ada"}, {"screen", "Layar"}, {"back", "Kamera belakang"}, {"front", "Kamera depan"}};
    private static final String[][] AUDIOS = {{"none", "Tidak ada"}, {"mic", "Mikrofon"}, {"internal", "Suara internal"}};

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable ticker = this::tick;
    private LinearLayout root;
    private String shown = "";
    private boolean visible, connectForm;
    private Runnable refresh = () -> { };
    private WebView web;
    /** Pilihan yang menunggu izin: {video|audio, jenis}. */
    private String[] waiting;
    private String notice = "";
    private AlertDialog dialog;
    private ValueCallback<Uri[]> fileWanted;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        joinFrom(getIntent());
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setFitsSystemWindows(true);
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        joinFrom(i);
        if (connectForm && shown.equals("connect")) shown = ""; // isi ulang formulir dengan data baru
    }

    /** Tautan dari kode QR hanya mengisi formulir; menyambung tetap lewat tombol. */
    private void joinFrom(Intent i) {
        Uri u = i == null || !Intent.ACTION_VIEW.equals(i.getAction()) ? null : i.getData();
        if (u == null || StreamService.get() != null) return;
        String host = u.getQueryParameter("host"), port = u.getQueryParameter("port"), pin = u.getQueryParameter("pin");
        i.setAction(null);
        if (host == null || port == null || !host.matches("\\d{1,3}(\\.\\d{1,3}){3}") || !port.matches("\\d{2,5}")) return;
        SharedPreferences.Editor e = getSharedPreferences("app", MODE_PRIVATE).edit().putString("host", host + ":" + port);
        if (pin != null && pin.matches("\\d{6}")) e.putString("joinPin", pin);
        e.apply();
        StreamService.error = "";
        connectForm = true;
    }

    @Override protected void onStart() { super.onStart(); visible = true; tick(); }

    @Override protected void onStop() { visible = false; main.removeCallbacks(ticker); super.onStop(); }

    /** Samakan tampilan dengan keadaan layanan dua kali per detik. */
    private void tick() {
        main.removeCallbacks(ticker);
        if (!visible) return;
        StreamService s = StreamService.get();
        String want = s != null && s.isServer() ? "server" : s != null && s.link() != null ? "device" : connectForm ? "connect" : "home";
        if (!want.equals(shown)) show(want);
        refresh.run();
        main.postDelayed(ticker, 500);
    }

    private void show(String screen) {
        shown = screen;
        if (dialog != null) { dialog.dismiss(); dialog = null; }
        if (web != null) { web.destroy(); web = null; }
        root.removeAllViews();
        refresh = () -> { };
        boolean busy = screen.equals("server") || screen.equals("device");
        if (busy) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        switch (screen) {
            case "server": showServer(); break;
            case "device": showDevice(); break;
            case "connect": showConnect(); break;
            default: showHome();
        }
    }

    // ---- layar ----

    private void showHome() {
        LinearLayout box = scroll();
        box.addView(text("LiveSwitcher", 28, TEXT, true));
        box.addView(text("Pakai HP ini sebagai apa?", 16, DIM, false));
        Button server = button("Server", true);
        server.setOnClickListener(v -> { StreamService.error = ""; startForegroundService(new Intent(this, StreamService.class).setAction(StreamService.SERVER)); });
        box.addView(server, wide(24));
        box.addView(text("Menerima semua perangkat, memilih yang tayang, dan membuka alamat web untuk penonton.", 14, DIM, false));
        Button device = button("Perangkat", false);
        device.setOnClickListener(v -> { StreamService.error = ""; connectForm = true; tick(); });
        box.addView(device, wide(20));
        box.addView(text("Mengirim layar, kamera, atau suara HP ini ke server.", 14, DIM, false));
        TextView err = text("", 14, ERR, false);
        box.addView(err, wide(20));
        refresh = () -> put(err, StreamService.error);
    }

    private void showConnect() {
        SharedPreferences p = getSharedPreferences("app", MODE_PRIVATE);
        LinearLayout box = scroll();
        box.addView(text("Sambungkan ke server", 24, TEXT, true));
        box.addView(text("Kedua HP harus di WiFi yang sama, atau perangkat ini memakai hotspot dari server.", 14, DIM, false));

        LinearLayout found = column();
        Button search = button("Cari server", false);
        box.addView(search, wide(18));
        box.addView(found);

        EditText host = field(box, "Alamat server", p.getString("host", ""), "192.168.1.10:8080", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText pin = field(box, "PIN dari HP server", p.getString("joinPin", ""), "6 angka", InputType.TYPE_CLASS_NUMBER);
        EditText name = field(box, "Nama perangkat ini", p.getString("name", Build.MODEL), "", InputType.TYPE_CLASS_TEXT);

        Runnable scan = () -> {
            search.setEnabled(false);
            search.setText("Mencari…");
            new Thread(() -> {
                List<Discovery.Found> list = Discovery.scan(2000);
                main.post(() -> {
                    if (!shown.equals("connect")) return;
                    search.setEnabled(true);
                    search.setText("Cari lagi");
                    found.removeAllViews();
                    for (Discovery.Found f : list) {
                        Button b = button(f.name + "\n" + f.host + ":" + f.port, false);
                        b.setOnClickListener(v -> { host.setText(f.host + ":" + f.port); pin.requestFocus(); });
                        found.addView(b, wide(8));
                    }
                    if (list.isEmpty()) found.addView(text("Server tidak ditemukan. Ketik alamat yang tampil di HP server.", 14, DIM, false));
                    else if (host.getText().length() == 0) host.setText(list.get(0).host + ":" + list.get(0).port);
                });
            }).start();
        };
        search.setOnClickListener(v -> scan.run());

        TextView err = text("", 14, ERR, false);
        box.addView(err, wide(12));
        Button go = button("Sambungkan", true);
        go.setOnClickListener(v -> {
            String h = host.getText().toString().trim().replaceFirst("^https?://", "").replaceAll("/.*$", "");
            String code = pin.getText().toString().trim();
            int port = 8080, i = h.indexOf(':');
            try {
                if (i >= 0) { port = Integer.parseInt(h.substring(i + 1)); h = h.substring(0, i); }
            } catch (NumberFormatException e) { h = ""; }
            if (h.isEmpty() || port < 1 || port > 65535) { StreamService.error = "Isi alamat server, misalnya 192.168.1.10:8080."; refresh.run(); return; }
            if (!code.matches("\\d{6}")) { StreamService.error = "PIN terdiri dari 6 angka."; refresh.run(); return; }
            String n = name.getText().toString().trim();
            p.edit().putString("host", h + ":" + port).putString("joinPin", code).putString("name", n).apply();
            startForegroundService(new Intent(this, StreamService.class).setAction(StreamService.DEVICE)
                    .putExtra("host", h).putExtra("port", port).putExtra("pin", code).putExtra("name", n));
        });
        box.addView(go, wide(8));
        Button back = button("Kembali", false);
        back.setOnClickListener(v -> { connectForm = false; StreamService.error = ""; tick(); });
        box.addView(back, wide(10));
        refresh = () -> put(err, StreamService.error);
        scan.run();
    }

    private void showDevice() {
        LinearLayout box = scroll();
        TextView title = text("", 26, TEXT, true), tally = text("", 16, TEXT, true);
        tally.setGravity(Gravity.CENTER);
        tally.setPadding(dp(12), dp(12), dp(12), dp(12));
        ImageView preview = new ImageView(this);
        preview.setAdjustViewBounds(true);
        preview.setContentDescription("Pratinjau kamera");
        box.addView(title);
        box.addView(tally, wide(10));
        LinearLayout.LayoutParams lp = wide(12);
        lp.height = dp(200);
        box.addView(preview, lp);
        Runnable panel = sourcePanel(box);
        Button stop = button("Putuskan", false);
        stop.setOnClickListener(v -> stopAll());
        box.addView(stop, wide(28));
        refresh = () -> {
            StreamService s = StreamService.get();
            DeviceLink l = s == null ? null : s.link();
            if (l == null) return;
            boolean ok = l.state() == DeviceLink.State.CONNECTED;
            put(title, ok ? "Perangkat " + l.number() : "Menyambung…");
            boolean v = l.live() && !s.videoKind.equals("none"), a = l.audioLive() && !s.audioKind.equals("none");
            put(tally, !ok ? "Mencari server, pastikan WiFi sama" : v && a ? "Gambar dan suara tayang" : v ? "Gambar tayang" : a ? "Suara tayang" : "Siap, belum ditayangkan");
            int color = v || a ? AIR : PANEL;
            if (!Integer.valueOf(color).equals(tally.getTag())) {
                tally.setTag(color);
                tally.setBackground(round(color));
            }
            byte[] f = s.preview();
            preview.setVisibility(f == null ? View.GONE : View.VISIBLE);
            if (f != null) preview.setImageBitmap(decode(f));
            panel.run();
        };
    }

    @SuppressLint("SetJavaScriptEnabled") // hanya memuat halaman milik aplikasi dari 127.0.0.1
    private void showServer() {
        StreamService s = StreamService.get();
        web = new WebView(this);
        web.setBackgroundColor(BG);
        web.getSettings().setJavaScriptEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return !"127.0.0.1".equals(r.getUrl().getHost());
            }
        });
        web.setWebChromeClient(new WebChromeClient() { // pemilih gambar untuk logo
            @Override public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileWanted != null) fileWanted.onReceiveValue(null);
                fileWanted = cb;
                try {
                    startActivityForResult(p.createIntent(), REQ_FILE);
                } catch (ActivityNotFoundException e) {
                    fileWanted = null;
                    notice = "Tidak ada aplikasi untuk memilih gambar.";
                    return false;
                }
                return true;
            }
        });
        web.loadUrl(s.controlUrl());
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        TextView err = text("", 14, ERR, false);
        err.setPadding(dp(12), 0, dp(12), 0);
        root.addView(err);
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(8), dp(8), dp(8), dp(8));
        bar.setBaselineAligned(false);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        Button share = button("Bagikan dari HP ini", true), stop = button("Hentikan", false);
        LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        a.rightMargin = dp(8);
        bar.addView(share, a);
        bar.addView(stop);
        root.addView(bar);
        stop.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle("Hentikan server?")
                .setMessage("Semua perangkat dan penonton akan terputus.")
                .setPositiveButton("Hentikan", (d, w) -> stopAll()).setNegativeButton("Batal", null).show());
        Runnable[] panel = {() -> { }};
        share.setOnClickListener(v -> {
            LinearLayout box = column();
            box.setPadding(dp(20), dp(4), dp(20), dp(8));
            panel[0] = sourcePanel(box);
            ScrollView sc = new ScrollView(this);
            sc.addView(box);
            dialog = new AlertDialog.Builder(this).setTitle("Bagikan dari HP server").setView(sc).setPositiveButton("Selesai", null).show();
            dialog.setOnDismissListener(d -> panel[0] = () -> { });
            panel[0].run();
        });
        refresh = () -> {
            StreamService x = StreamService.get();
            if (x == null) return;
            String e = !notice.isEmpty() ? notice : StreamService.error;
            put(err, e);
            err.setVisibility(e.isEmpty() ? View.GONE : View.VISIBLE);
            boolean on = !x.videoKind.equals("none") || !x.audioKind.equals("none");
            put(share, on ? "HP ini: " + name(VIDEOS, x.videoKind, "") + name(AUDIOS, x.audioKind, x.videoKind.equals("none") ? "" : " + ") : "Bagikan dari HP ini");
            panel[0].run();
        };
    }

    /** Hindari menggambar ulang (dan pengumuman pembaca layar) bila teksnya sama. */
    private static void put(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }

    private static String name(String[][] list, String key, String prefix) {
        for (String[] o : list) if (o[0].equals(key) && !key.equals("none")) return prefix + o[1];
        return "";
    }

    /** Pilihan gambar dan suara; dipakai mode perangkat maupun server. */
    private Runnable sourcePanel(LinearLayout box) {
        List<Button> all = new ArrayList<>();
        for (int g = 0; g < 2; g++) {
            String type = g == 0 ? StreamService.VIDEO : StreamService.AUDIO;
            box.addView(text(g == 0 ? "Gambar" : "Suara", 16, TEXT, true), wide(18));
            String[][] opts = g == 0 ? VIDEOS : AUDIOS;
            for (int i = 0; i < opts.length; i += 2) {
                LinearLayout row = new LinearLayout(this);
                for (int j = i; j < i + 2; j++) {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
                    if (j > i) lp.leftMargin = dp(8);
                    if (j >= opts.length) { row.addView(new View(this), lp); continue; }
                    String kind = opts[j][0];
                    Button b = button(opts[j][1], false);
                    b.setTag(type + kind);
                    b.setOnClickListener(v -> choose(type, kind));
                    if (kind.equals("internal") && Build.VERSION.SDK_INT < 29) { b.setEnabled(false); b.setAlpha(.4f); }
                    row.addView(b, lp);
                    all.add(b);
                }
                box.addView(row, wide(8));
            }
        }
        TextView err = text("", 14, ERR, false);
        box.addView(err, wide(10));
        return () -> {
            StreamService s = StreamService.get();
            if (s == null) return;
            for (Button b : all) {
                boolean on = b.getTag().equals(StreamService.VIDEO + s.videoKind) || b.getTag().equals(StreamService.AUDIO + s.audioKind);
                if (b.isSelected() == on) continue;
                b.setSelected(on);
                b.setBackground(round(on ? AMBER : PANEL));
                b.setTextColor(on ? DARK : TEXT);
            }
            put(err, !notice.isEmpty() ? notice : StreamService.error);
        };
    }

    // ---- izin ----

    private void choose(String type, String kind) {
        notice = "";
        waiting = new String[]{type, kind};
        String need = kind.equals("back") || kind.equals("front") ? Manifest.permission.CAMERA
                : kind.equals("mic") || kind.equals("internal") ? Manifest.permission.RECORD_AUDIO : null;
        if (need != null && checkSelfPermission(need) != PackageManager.PERMISSION_GRANTED) requestPermissions(new String[]{need}, REQ_PERMISSION);
        else afterPermission();
    }

    @Override public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        super.onRequestPermissionsResult(req, p, r);
        if (req != REQ_PERMISSION || waiting == null) return;
        if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) afterPermission();
        else { waiting = null; notice = "Izin ditolak. Aktifkan lewat Setelan > Aplikasi > LiveSwitcher > Izin."; }
    }

    private void afterPermission() {
        StreamService s = StreamService.get();
        if (s == null || waiting == null) return;
        boolean project = waiting[1].equals("screen") || (waiting[1].equals("internal") && !s.videoKind.equals("screen"));
        if (project) startActivityForResult(((MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE)).createScreenCaptureIntent(), REQ_PROJECTION);
        else apply(0, null);
    }

    @Override protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req == REQ_FILE) {
            if (fileWanted != null) fileWanted.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(code, data));
            fileWanted = null;
            return;
        }
        if (req != REQ_PROJECTION || waiting == null) return;
        if (code == RESULT_OK && data != null) apply(code, data);
        else { waiting = null; notice = "Berbagi layar dibatalkan."; }
    }

    private void apply(int code, Intent data) {
        String[] w = waiting;
        waiting = null;
        if (StreamService.get() == null) return;
        startService(new Intent(this, StreamService.class).setAction(w[0]).putExtra("kind", w[1]).putExtra("code", code).putExtra("data", data));
    }

    private void stopAll() {
        StreamService.error = "";
        connectForm = false;
        stopService(new Intent(this, StreamService.class));
        main.postDelayed(ticker, 100);
    }

    @Override public void onBackPressed() {
        if (shown.equals("connect")) { connectForm = false; StreamService.error = ""; tick(); }
        else if (shown.equals("home")) super.onBackPressed();
        else moveTaskToBack(true); // siaran tetap jalan; berhenti lewat tombolnya
    }

    @Override protected void onDestroy() {
        if (dialog != null) dialog.dismiss();
        if (web != null) web.destroy();
        super.onDestroy();
    }

    // ---- pembuat tampilan ----

    private Bitmap decode(byte[] f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = 4;
        Bitmap b = BitmapFactory.decodeByteArray(f, Sink.HEADER, f.length - Sink.HEADER, o);
        if (b == null || f[2] == 0) return b;
        Matrix m = new Matrix();
        m.postRotate(f[2] * 90);
        return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout scroll() {
        ScrollView s = new ScrollView(this);
        LinearLayout l = column();
        l.setPadding(dp(20), dp(24), dp(20), dp(24));
        s.addView(l);
        root.addView(s, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return l;
    }

    private LinearLayout.LayoutParams wide(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, dp(4), 0, dp(4));
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private GradientDrawable round(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(8));
        return d;
    }

    private Button button(String s, boolean primary) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(primary ? DARK : TEXT);
        b.setBackground(round(primary ? AMBER : PANEL));
        b.setMinHeight(dp(52));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        return b;
    }

    private EditText field(LinearLayout box, String label, String value, String hint, int type) {
        TextView l = text(label, 14, DIM, false);
        box.addView(l, wide(14));
        EditText e = new EditText(this);
        e.setId(View.generateViewId());
        l.setLabelFor(e.getId());
        e.setInputType(type);
        e.setText(value);
        e.setHint(hint);
        e.setTextColor(TEXT);
        e.setHintTextColor(0xFF7A828A);
        e.setSingleLine(true);
        box.addView(e, wide(0));
        return e;
    }
}
