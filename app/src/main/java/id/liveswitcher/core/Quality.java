package id.liveswitcher.core;

/** Preset kualitas gambar yang dikirim server ke semua perangkat. */
public enum Quality {
    low(854, 50, 12), mid(1280, 60, 20), high(1920, 70, 25);

    /** Sisi terpanjang gambar (piksel), mutu JPEG (0-100), dan frame per detik. */
    public final int size, jpeg, fps;

    Quality(int size, int jpeg, int fps) {
        this.size = size;
        this.jpeg = jpeg;
        this.fps = fps;
    }

    public static Quality of(String s) {
        for (Quality q : values()) if (q.name().equals(s)) return q;
        return mid;
    }
}
