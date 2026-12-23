package id.liveswitcher;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.os.Build;

import id.liveswitcher.core.Sink;

/** Merekam mikrofon, atau suara internal aplikasi (Android 10+). */
final class AudioCapture {
    private final AudioRecord rec;
    private final Thread thread;
    private volatile boolean running = true;

    /** projection null = mikrofon. */
    @SuppressLint({"MissingPermission", "NewApi"}) // izin dan versi diperiksa di MainActivity
    AudioCapture(MediaProjection projection, Sink sink) {
        AudioFormat f = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(Sink.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
        int min = AudioRecord.getMinBufferSize(Sink.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord.Builder b = new AudioRecord.Builder().setAudioFormat(f).setBufferSizeInBytes(Math.max(min, Sink.SAMPLES * 8));
        if (projection == null) b.setAudioSource(MediaRecorder.AudioSource.MIC);
        else if (Build.VERSION.SDK_INT >= 29) b.setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build());
        else throw new UnsupportedOperationException("Suara internal butuh Android 10 ke atas.");
        rec = b.build();
        try {
            rec.startRecording();
        } catch (IllegalStateException e) {
            rec.release();
            throw e;
        }
        thread = new Thread(() -> {
            short[] s = new short[Sink.SAMPLES];
            while (running) {
                int n = rec.read(s, 0, s.length);
                if (n < 0) break;
                byte[] out = new byte[Sink.HEADER + n * 2];
                out[0] = Sink.AUDIO;
                for (int i = 0, p = Sink.HEADER; i < n; i++) {
                    out[p++] = (byte) s[i];
                    out[p++] = (byte) (s[i] >> 8);
                }
                sink.audio(out);
            }
            rec.release();
        }, "audio");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    void stop() {
        running = false;
        try { rec.stop(); } catch (IllegalStateException ignored) { }
    }
}
