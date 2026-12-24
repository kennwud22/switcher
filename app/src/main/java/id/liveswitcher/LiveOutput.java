package id.liveswitcher;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import id.liveswitcher.core.LiveSender;

/** Meneruskan tayangan yang sudah diencode ke layanan siaran. */
final class LiveOutput implements ProgramEncoder.Output {
    private final LiveSender sender;
    private final LiveSender.Events events;

    LiveOutput(String url, String key, LiveSender.Events events) {
        this.events = events;
        sender = new LiveSender(url, key, events);
    }

    @Override public void formats(ProgramEncoder e, MediaFormat v, MediaFormat a) {
        List<byte[]> all = nals(v.getByteBuffer("csd-0"));
        if (v.containsKey("csd-1")) all.addAll(nals(v.getByteBuffer("csd-1")));
        byte[] sps = null, pps = null;
        for (byte[] n : all) {
            if ((n[0] & 31) == 7) sps = n;
            if ((n[0] & 31) == 8) pps = n;
        }
        if (sps == null || pps == null) { failed("Encoder HP ini tidak cocok untuk siaran."); return; }
        sender.start(sps, pps, bytes(a.getByteBuffer("csd-0")), e.w, e.h, e.fps, e.bitrate, ProgramEncoder.AUDIO_BITRATE);
    }

    @Override public void sample(boolean video, ByteBuffer d, MediaCodec.BufferInfo i) {
        long ms = i.presentationTimeUs / 1000;
        if (!video) { sender.audio(ms, bytes(d)); return; }
        List<byte[]> l = nals(d);
        l.removeIf(n -> (n[0] & 31) == 7 || (n[0] & 31) == 8 || (n[0] & 31) == 9);
        if (!l.isEmpty()) sender.video(ms, (i.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0, l);
    }

    @Override public void failed(String why) { events.live("failed", why); }

    void close() { sender.stop(); }

    private static byte[] bytes(ByteBuffer b) {
        ByteBuffer d = b.duplicate();
        byte[] r = new byte[d.remaining()];
        d.get(r);
        return r;
    }

    /** Potong Annex B menjadi NAL tanpa kode awal. */
    private static List<byte[]> nals(ByteBuffer b) {
        byte[] d = bytes(b);
        List<byte[]> out = new ArrayList<>();
        int start = -1;
        for (int i = 0; i + 2 < d.length; i++) {
            if (d[i] != 0 || d[i + 1] != 0 || d[i + 2] != 1) continue;
            if (start >= 0) out.add(java.util.Arrays.copyOfRange(d, start, i > start && d[i - 1] == 0 ? i - 1 : i));
            start = i + 3;
            i += 2;
        }
        if (start >= 0 && start < d.length) out.add(java.util.Arrays.copyOfRange(d, start, d.length));
        out.removeIf(n -> n.length == 0);
        return out;
    }
}
