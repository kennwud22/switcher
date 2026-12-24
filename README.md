# LiveSwitcher

Aplikasi Android untuk siaran langsung di jaringan lokal. Satu HP menjadi **server** (switcher), HP lain dengan aplikasi yang sama menjadi **perangkat** pengirim. Penonton cukup membuka alamat web di browser.

## Cara pakai

1. Pasang APK yang sama di semua HP, sambungkan ke satu WiFi (atau hotspot HP server).
2. HP utama: pilih **Server**. Alamat web dan PIN tampil di panel.
3. HP lain: pilih **Perangkat**, pilih server yang ditemukan, isi PIN, **Sambungkan**. Nomor 1, 2, 3 dan seterusnya diberikan otomatis.
4. Di tiap perangkat pilih **Gambar** (layar, kamera belakang/depan) dan **Suara** (mikrofon, suara internal). Keduanya bisa dipilih terpisah.
5. Di server, ketuk kartu sumber untuk menayangkan, aktifkan suara perangkat di bagian Audio (awalnya senyap). **Bagikan dari HP ini** mengirim layar, kamera, atau suara HP server.
6. Penonton membuka `http://alamat-server:8080` dan mengetuk **Nyalakan suara** (browser melarang suara otomatis). Switcher juga bisa dibuka dari laptop di `http://alamat-server:8080/control` dengan PIN.

## Fitur panel

- **Siapkan dulu:** atur sumber dan tata letak di pratinjau, lalu tekan **Tayangkan**.
- **Siaran ke internet:** RTMP/RTMPS ke YouTube, Facebook, atau layanan lain. HP server butuh internet. Kunci siaran disimpan hanya di HP server.
- **Galeri:** video dan gambar dikirim ke HP server lalu diputar sebagai sumber.
- **Kendali kamera:** ganti kamera, zoom, dan senter dari panel.
- **Kode QR:** untuk penonton dan untuk perangkat. QR perangkat memuat PIN.
- **Teks, logo, papan skor, teks berjalan:** ikut tampil di penonton, rekaman, dan siaran internet.

## Build

`./gradlew assembleRelease` (JDK 17, Android SDK 34). GitHub Actions juga membuat APK di setiap push; hasilnya ada di tab Actions, artefak `LiveSwitcher-apk`.

## Batasan

- Android 8.0 ke atas; suara internal butuh Android 10, dan sebagian aplikasi melarang suaranya direkam.
- Video bawaannya JPEG: cocok untuk semua browser, tetapi boros WiFi. Pilih **H.264** di Pengaturan untuk menghemat. Bila ada penonton yang browsernya tidak mendukung, server kembali ke JPEG sendiri.
- Rekaman tersimpan di `Movies/LiveSwitcher`. Selama merekam atau siaran ke internet, video memakai JPEG, dan transisi memudar tidak ikut terekam.
- Lalu lintas tidak dienkripsi. Pakai di jaringan yang Anda percaya, dan aktifkan "Penonton wajib PIN" bila perlu.
- Tanpa secret `KEYSTORE_BASE64` (lihat di bawah), setiap build memakai kunci berbeda dan versi lama harus dihapus dulu.

## Kunci APK tetap

Buat secret bernama `KEYSTORE_BASE64` di Settings > Secrets and variables > Actions, isinya file PKCS12 dalam base64 (alias dan kata sandi `liveswitcher`). Simpan file aslinya baik-baik dan jangan masukkan ke repo ini.

## Struktur

- `core/` Java murni tanpa API Android: WebSocket, HTTP, switcher, mixer audio, pencarian server.
- `StreamService`, `ScreenCapture`, `CameraCapture`, `AudioCapture`, `MainActivity`: bagian Android.
- `assets/web/`: halaman penonton dan panel switcher.
