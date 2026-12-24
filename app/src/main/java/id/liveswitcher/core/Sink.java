package id.liveswitcher.core;

/** Tujuan hasil tangkapan: tautan ke server (mode perangkat) atau hub langsung (mode server). */
public interface Sink {
    int HEADER = 4;
    byte VIDEO = 1, AUDIO = 2, STREAM = 3;
    int STREAM_HEADER = 8;
    int SAMPLE_RATE = 44100;
    /** 20 ms audio mono 16-bit. */
    int SAMPLES = SAMPLE_RATE / 50;
    /** Laju frame saat sumber tidak sedang tayang; cukup untuk gambar mini di panel. */
    int IDLE_FPS = 3;

    /** false bila frame sebelumnya belum selesai terkirim; penangkap sebaiknya melewati frame. */
    boolean videoReady();

    /** frame = [VIDEO][0][rotasi/90][0] + data JPEG. */
    void video(byte[] frame);

    /**
     * Satu frame H.264: [STREAM][0][rotasi/90][1 bila keyframe][waktu ms, 4 byte big-endian] + data Annex B.
     * Keyframe harus diawali SPS dan PPS.
     * @return false bila aliran terputus dan baru bisa lanjut dari keyframe berikutnya
     */
    boolean stream(byte[] frame);

    /** true bila sumber ini diminta mengirim H.264, bukan JPEG. */
    boolean h264();

    /** frame = [AUDIO][0][0][0] + PCM 16-bit little-endian mono. */
    void audio(byte[] frame);

    Quality quality();

    boolean live();

    /** video: none|screen|camera|file, audio: none|mic|internal|file */
    void source(String video, String audio);

    /** Keadaan kamera: "back|front zoom maksZoom adaSenter senter" (zoom dalam persen), atau "-" bila kamera mati. */
    void camera(String state);

    /** Kesehatan HP: "baterai mengisi suhuX10 rssi". */
    void info(String info);
}
