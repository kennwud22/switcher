package id.liveswitcher.core;

/** Tujuan hasil tangkapan: tautan ke server (mode perangkat) atau hub langsung (mode server). */
public interface Sink {
    int HEADER = 4;
    byte VIDEO = 1, AUDIO = 2;
    int SAMPLE_RATE = 44100;
    /** 20 ms audio mono 16-bit. */
    int SAMPLES = SAMPLE_RATE / 50;
    /** Laju frame saat sumber tidak sedang tayang; cukup untuk gambar mini di panel. */
    int IDLE_FPS = 3;

    /** false bila frame sebelumnya belum selesai terkirim; penangkap sebaiknya melewati frame. */
    boolean videoReady();

    /** frame = [VIDEO][0][rotasi/90][0] + data JPEG. */
    void video(byte[] frame);

    /** frame = [AUDIO][0][0][0] + PCM 16-bit little-endian mono. */
    void audio(byte[] frame);

    Quality quality();

    boolean live();

    /** video: none|screen|camera, audio: none|mic|internal */
    void source(String video, String audio);
}
