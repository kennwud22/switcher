package id.liveswitcher;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Menyimpan tayangan ke MP4 di HP server. */
final class Mp4Output implements ProgramEncoder.Output {
    interface Failed { void failed(); }

    private final Context ctx;
    private final Failed onFail;
    private final String name = "LiveSwitcher_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date()) + ".mp4";
    private final Uri uri;
    private final File file;
    private final ParcelFileDescriptor fd;
    private final MediaMuxer muxer;
    private int videoTrack, audioTrack;
    private long zeroUs = -1, lastVideoUs = -1, lastAudioUs = -1;
    private boolean started, closed;
    private volatile String failure;

    Mp4Output(Context ctx, Failed onFail) throws IOException {
        this.ctx = ctx;
        this.onFail = onFail;
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/LiveSwitcher");
            v.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = ctx.getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("Penyimpanan menolak file rekaman.");
            file = null;
            fd = ctx.getContentResolver().openFileDescriptor(uri, "rw");
        } else {
            uri = null;
            file = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES), name);
            fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE);
        }
        if (fd == null) throw new IOException("File rekaman tidak bisa dibuka.");
        try {
            muxer = new MediaMuxer(fd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        } catch (IOException | RuntimeException e) {
            fd.close();
            discard();
            throw e;
        }
    }

    @Override public synchronized void formats(ProgramEncoder e, MediaFormat v, MediaFormat a) {
        if (closed) return;
        videoTrack = muxer.addTrack(v);
        audioTrack = muxer.addTrack(a);
        muxer.start();
        started = true;
    }

    @Override public synchronized void sample(boolean video, ByteBuffer d, MediaCodec.BufferInfo i) {
        if (closed || failure != null) return;
        if (zeroUs < 0) zeroUs = i.presentationTimeUs;
        long t = Math.max(0, i.presentationTimeUs - zeroUs);
        if (video) t = lastVideoUs = Math.max(t, lastVideoUs + 1);
        else t = lastAudioUs = Math.max(t, lastAudioUs + 1);
        i.presentationTimeUs = t;
        try {
            muxer.writeSampleData(video ? videoTrack : audioTrack, d, i);
        } catch (RuntimeException e) {
            failed("Penyimpanan penuh atau tidak bisa ditulis.");
        }
    }

    @Override public void failed(String why) {
        if (failure != null) return;
        failure = why;
        onFail.failed();
    }

    /** @return pesan untuk operator */
    synchronized String close() {
        closed = true;
        boolean ok = false;
        try {
            if (started) { muxer.stop(); ok = lastVideoUs > 0; }
        } catch (IllegalStateException ignored) {
            // file tidak utuh
        }
        muxer.release();
        try { fd.close(); } catch (IOException ignored) { }
        String where = Build.VERSION.SDK_INT >= 29 ? "Movies/LiveSwitcher/" + name : String.valueOf(file);
        if (ok) publish();
        else discard();
        return ok ? (failure == null ? "" : "Rekaman berhenti: " + failure + " ") + "Tersimpan di " + where
                : "Rekaman gagal: " + (failure == null ? "tidak ada gambar yang terekam." : failure);
    }

    private void publish() {
        if (uri == null) return;
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        ctx.getContentResolver().update(uri, v, null, null);
    }

    private void discard() {
        ContentResolver r = ctx.getContentResolver();
        if (uri != null) r.delete(uri, null, null);
        else if (file != null && !file.delete()) file.deleteOnExit();
    }
}
