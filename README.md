# LiveSwitcher

Aplikasi Android untuk siaran langsung di jaringan lokal. Satu HP menjadi **server** (switcher), HP lain dengan aplikasi yang sama menjadi **perangkat** pengirim. Penonton cukup membuka alamat web di browser.

## Cara pakai

1. Pasang APK yang sama di semua HP, sambungkan ke satu WiFi (atau hotspot HP server).
2. HP utama: pilih **Server**. Alamat web dan PIN tampil di panel.
3. HP lain: pilih **Perangkat**, pilih server yang ditemukan, isi PIN, **Sambungkan**. Nomor 1, 2, 3 dan seterusnya diberikan otomatis.
4. Di tiap perangkat pilih **Gambar** (layar, kamera belakang/depan) dan **Suara** (mikrofon, suara internal). Keduanya bisa dipilih terpisah.
5. Di server, ketuk kartu sumber untuk menayangkan, aktifkan suara perangkat di bagian Audio (awalnya senyap). **Bagikan dari HP ini** mengirim layar, kamera, atau suara HP server.
6. Penonton membuka `http://alamat-server:8080` dan mengetuk **Nyalakan suara** (browser melarang suara otomatis). Switcher juga bisa dibuka dari laptop di `http://alamat-server:8080/control` dengan PIN.

## Build

`./gradlew assembleDebug` (JDK 17, Android SDK 34). GitHub Actions juga membuat APK di setiap push; hasilnya ada di tab Actions, artefak `LiveSwitcher-apk`.

## Batasan

- Android 8.0 ke atas; suara internal butuh Android 10, dan sebagian aplikasi melarang suaranya direkam.
- Video dikirim sebagai JPEG beruntun: ringan bagi server dan pindah sumber seketika, tetapi butuh bandwidth WiFi lebih besar daripada H.264. Pakai WiFi 5 GHz atau kualitas Hemat bila tersendat.
- Lalu lintas tidak dienkripsi. Pakai di jaringan yang Anda percaya, dan aktifkan "Penonton wajib PIN" bila perlu.
- APK debug dari setiap build memakai kunci berbeda, jadi hapus versi lama sebelum memasang yang baru.

## Struktur

- `core/` Java murni tanpa API Android: WebSocket, HTTP, switcher, mixer audio, pencarian server.
- `StreamService`, `ScreenCapture`, `CameraCapture`, `AudioCapture`, `MainActivity`: bagian Android.
- `assets/web/`: halaman penonton dan panel switcher.
