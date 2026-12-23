package id.liveswitcher.core;

/** Preset kualitas gambar yang dikirim server ke semua perangkat. */
public enum Quality {
    low(854, 50, 12, 1200000), mid(1280, 60, 20, 3000000), high(1920, 70, 25, 6000000);

    /** Sisi terpanjang gambar (piksel), mutu JPEG (0-100), frame per detik, dan bit per detik untuk H.264. */
    public final int size, jpeg, fps, bitrate;

    Quality(int size, int jpeg, int fps, int bitrate) {
        this.size = size;
        this.jpeg = jpeg;
        this.fps = fps;
        this.bitrate = bitrate;
    }

    public static Quality of(String s) {
        for (Quality q : values()) if (q.name().equals(s)) return q;
        return mid;
    }
}
