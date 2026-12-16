package dev.aniclock;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.LruCache;
import java.io.ByteArrayOutputStream;

/**
 * Renders a single AniClock home-screen widget frame at an arbitrary animation timestamp {@code timeMs}.
 * Uses the exact same pixel-art assets, spacing, size scaling and monochrome tint as the lock screen.
 */
final class WidgetRenderer {
    static final int MIN_WIDTH = 64, MAX_WIDTH = 1440;
    static final int MIN_HEIGHT = 40, MAX_HEIGHT = 960;

    private static final LruCache<String, GifFrames> GIF_CACHE = new LruCache<>(28);

    private WidgetRenderer() { }

    static GifFrames loadGlyph(Context context, int style, char c) {
        String file = Digits.fileFor(c);
        if (file == null) return null;
        boolean wantStatic = style == Config.STYLE_STATIC;
        String key = (wantStatic ? "s:" : "a:") + file;
        synchronized (GIF_CACHE) {
            GifFrames cached = GIF_CACHE.get(key);
            if (cached != null) return cached;
        }
        DigitSet.Source src = ModuleAssets.of(context.getAssets());
        byte[] bytes = wantStatic ? src.read(Digits.STATIC, file) : null;
        if (bytes == null && wantStatic && c == ':') bytes = src.read(Digits.STATIC, "dot.gif");
        GifFrames decoded = bytes != null ? GifFrames.decode(bytes) : null;
        if (decoded == null) {
            bytes = src.read(Digits.ANIMATED, file);
            if (bytes == null && c == ':') bytes = src.read(Digits.ANIMATED, "dot.gif");
            decoded = bytes != null ? GifFrames.decode(bytes) : null;
        }
        if (decoded != null) {
            synchronized (GIF_CACHE) {
                GIF_CACHE.put(key, decoded);
            }
        }
        return decoded;
    }

    static Bitmap render(Context context, String timeText, int style, int sizePct, int spacingPct,
                         boolean tint, int tintColor, int widthPx, int heightPx, int timeMs) {
        int w = clamp(widthPx, MIN_WIDTH, MAX_WIDTH);
        int h = clamp(heightPx, MIN_HEIGHT, MAX_HEIGHT);
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        if (timeText == null || timeText.isEmpty()) return out;

        int len = timeText.length();
        Bitmap[] glyphs = new Bitmap[len];
        int validCount = 0;
        for (int i = 0; i < len; i++) {
            GifFrames gf = loadGlyph(context, style, timeText.charAt(i));
            if (gf != null) {
                glyphs[i] = style == Config.STYLE_STATIC ? gf.frameAt(0) : gf.frameAt(timeMs);
                if (glyphs[i] != null) validCount++;
            }
        }
        if (validCount == 0) return out;

        float spacing = clamp(spacingPct, Config.SPACING_MIN, Config.SPACING_MAX) / 100f;
        int clampedSize = clamp(sizePct, Config.SIZE_MIN, Config.SIZE_MAX);
        float baseH = h * 0.72f;
        float glyphH = Math.min(h * 0.94f, baseH * clampedSize / (float) Config.SIZE_DEFAULT);

        float totalW = 0f;
        int lastValid = -1;
        for (int i = 0; i < len; i++) {
            if (glyphs[i] != null) lastValid = i;
        }
        for (int i = 0; i < len; i++) {
            Bitmap b = glyphs[i];
            if (b == null) continue;
            float gw = glyphWidth(b, glyphH);
            totalW += (i == lastValid) ? gw : gw * spacing;
        }
        if (totalW <= 0f) return out;

        float padX = Math.max(4f, w * 0.03f);
        float scale = ClockRenderer.fitScale(totalW, w - 2f * padX);
        float drawH = glyphH * scale;
        float drawTotalW = totalW * scale;
        float x = (w - drawTotalW) / 2f;
        float top = (h - drawH) / 2f;

        Paint paint = new Paint();
        paint.setAntiAlias(false);
        paint.setFilterBitmap(false);
        paint.setDither(false);
        if (tint) paint.setColorFilter(new ColorMatrixColorFilter(DigitSet.monochrome(tintColor)));

        Canvas canvas = new Canvas(out);
        Rect srcRect = new Rect();
        RectF dstRect = new RectF();
        for (int i = 0; i < len; i++) {
            Bitmap b = glyphs[i];
            if (b == null) continue;
            float gw = glyphWidth(b, drawH);
            srcRect.set(0, 0, b.getWidth(), b.getHeight());
            dstRect.set(Math.round(x), Math.round(top), Math.round(x + gw), Math.round(top + drawH));
            canvas.drawBitmap(b, srcRect, dstRect, paint);
            x += (i == lastValid) ? gw : gw * spacing;
        }
        return out;
    }

    static byte[] renderPng(Context context, String timeText, int style, int sizePct, int spacingPct,
                            boolean tint, int tintColor, int widthPx, int heightPx, int timeMs) {
        Bitmap bmp = render(context, timeText, style, sizePct, spacingPct, tint, tintColor, widthPx, heightPx, timeMs);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)) return null;
            return baos.toByteArray();
        } finally {
            bmp.recycle();
        }
    }

    private static float glyphWidth(Bitmap b, float height) {
        int iw = b.getWidth(), ih = b.getHeight();
        return iw > 0 && ih > 0 ? height * iw / (float) ih : height * 0.45f;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
