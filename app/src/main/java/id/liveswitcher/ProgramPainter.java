package id.liveswitcher;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;

import java.util.IdentityHashMap;
import java.util.Map;

import id.liveswitcher.core.Hub;
import id.liveswitcher.core.Sink;

/** Menggambar tayangan ke Canvas dengan tata letak yang sama seperti Player di player.js. */
final class ProgramPainter {
    private final Paint image = new Paint(Paint.FILTER_BITMAP_FLAG), fill = new Paint(), type = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Hasil dekode frame yang masih tayang; layar diam tidak didekode berulang. */
    private Map<byte[], Bitmap> decoded = new IdentityHashMap<>();
    private byte[] logoData;
    private Bitmap logo;
    private String ticker = "";
    private long tickerFrom;

    ProgramPainter() { type.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)); }

    void paint(Canvas c, int w, int h, Hub.Program p) {
        Map<byte[], Bitmap> next = new IdentityHashMap<>();
        for (byte[] f : p.frames) {
            if (f == null) continue;
            Bitmap b = decoded.get(f);
            if (b == null) b = BitmapFactory.decodeByteArray(f, Sink.HEADER, f.length - Sink.HEADER);
            if (b != null) next.put(f, b);
        }
        decoded = next;
        c.drawColor(Color.BLACK);
        RectF[] boxes = boxes(w, h, p);
        for (int i = 0; i < boxes.length && i < p.frames.length; i++) {
            Bitmap b = decoded.get(p.frames[i]);
            if (b == null) continue;
            RectF r = boxes[i];
            if (p.layout.equals("pip") && i == 1) {
                float e = Math.max(1, Math.min(w, h) * .004f);
                fill.setColor(Color.WHITE);
                c.drawRect(r.left - e, r.top - e, r.right + e, r.bottom + e, fill);
            }
            int rot = p.frames[i][2] & 3;
            float[] s = size(b, rot);
            float k = Math.min(r.width() / s[0], r.height() / s[1]);
            c.save();
            c.translate(r.centerX(), r.centerY());
            c.rotate(rot * 90);
            c.scale(k, k);
            c.drawBitmap(b, -b.getWidth() / 2f, -b.getHeight() / 2f, image);
            c.restore();
        }
        overlay(c, w, h, p);
    }

    private static float[] size(Bitmap b, int rot) {
        return (rot & 1) == 1 ? new float[]{b.getHeight(), b.getWidth()} : new float[]{b.getWidth(), b.getHeight()};
    }

    private RectF[] boxes(float w, float h, Hub.Program p) {
        float g = Math.round(Math.min(w, h) * .008f);
        switch (p.layout) {
            case "split":
                return w >= h ? new RectF[]{new RectF(0, 0, (w - g) / 2, h), new RectF((w + g) / 2, 0, w, h)}
                        : new RectF[]{new RectF(0, 0, w, (h - g) / 2), new RectF(0, (h + g) / 2, w, h)};
            case "grid": {
                RectF[] r = new RectF[4];
                for (int i = 0; i < 4; i++) {
                    float x = (i % 2) * (w + g) / 2, y = (i >> 1) * (h + g) / 2;
                    r[i] = new RectF(x, y, x + (w - g) / 2, y + (h - g) / 2);
                }
                return r;
            }
            case "pip": {
                Bitmap b = p.frames[1] == null ? null : decoded.get(p.frames[1]);
                float[] s = b == null ? new float[]{16, 9} : size(b, p.frames[1][2] & 3);
                float k = Math.min(w * .3f / s[0], h * .38f / s[1]), m = Math.min(w, h) * .035f;
                return new RectF[]{new RectF(0, 0, w, h), new RectF(w - m - s[0] * k, h - m - s[1] * k - band(w, h, p), w - m, h - m - band(w, h, p))};
            }
            default:
                return new RectF[]{new RectF(0, 0, w, h)};
        }
    }

    private void overlay(Canvas c, float w, float h, Hub.Program p) {
        float u = Math.min(w, h), m = u * .04f, band = band(w, h, p), top = 0;
        if (p.score) top = m + board(c, w, m, u, p);
        if (band > 0) {
            if (!p.ticker.equals(ticker)) { ticker = p.ticker; tickerFrom = System.currentTimeMillis(); }
            type.setTextSize(u * .05f);
            fill.setColor(0xD1000000);
            c.drawRect(0, h - band, w, h, fill);
            float run = w + type.measureText(ticker), x = w - (System.currentTimeMillis() - tickerFrom) / 1000f * u * .16f % run;
            label(c, ticker, x, h - band / 2);
        } else ticker = "";
        if (p.logo != logoData) {
            logoData = p.logo;
            logo = logoData == null ? null : BitmapFactory.decodeByteArray(logoData, 0, logoData.length);
        }
        if (logo != null) {
            float k = Math.min(w * .2f / logo.getWidth(), h * .16f / logo.getHeight()), lw = logo.getWidth() * k, lh = logo.getHeight() * k;
            float x = p.logoPos.charAt(1) == 'l' ? m : w - m - lw, y = p.logoPos.charAt(0) == 't' ? m : h - m - lh - band;
            c.drawBitmap(logo, null, new RectF(x, y, x + lw, y + lh), image);
        }
        if (p.text.isEmpty()) return;
        float px = u * .06f;
        type.setTextSize(px);
        float tw = type.measureText(p.text), room = w - 2 * m - px * 1.4f;
        if (tw > room) {
            px *= room / tw;
            type.setTextSize(px);
            tw = type.measureText(p.text);
        }
        float bh = px * 1.8f, y = p.textPos.equals("top") ? top + m : h - m - bh - band;
        fill.setColor(0xB8000000);
        c.drawRect(m, y, m + tw + px * 1.4f, y + bh, fill);
        label(c, p.text, m + px * .7f, y + bh / 2);
    }

    private void label(Canvas c, String s, float x, float middle) {
        type.setColor(Color.WHITE);
        c.drawText(s, x, middle - (type.ascent() + type.descent()) / 2, type);
    }

    private static float band(float w, float h, Hub.Program p) { return p.ticker.isEmpty() ? 0 : Math.min(w, h) * .085f; }

    private float board(Canvas c, float w, float m, float u, Hub.Program p) {
        String[] t = {p.teamA, String.valueOf(p.pointA), String.valueOf(p.pointB), p.teamB, p.clock / 60 + ":" + (p.clock % 60 < 10 ? "0" : "") + p.clock % 60};
        int[] color = {0xFF14171C, 0xFFB3201C, 0xFFB3201C, 0xFF14171C, 0xFF3A414A};
        float px = u * .05f, sum;
        float[] s = new float[t.length];
        while (true) {
            type.setTextSize(px);
            sum = 0;
            for (int i = 0; i < t.length; i++) sum += s[i] = Math.max(px * 1.8f, type.measureText(t[i]) + px * 1.1f);
            if (sum <= w - 2 * m + 1 || px < 2) break;
            px *= (w - 2 * m) / sum;
        }
        float bh = px * 1.7f, x = (w - sum) / 2;
        for (int i = 0; i < t.length; i++) {
            fill.setColor(color[i]);
            c.drawRect(x, m, x + s[i], m + bh, fill);
            label(c, t[i], x + (s[i] - type.measureText(t[i])) / 2, m + bh / 2);
            x += s[i];
        }
        return bh;
    }
}
