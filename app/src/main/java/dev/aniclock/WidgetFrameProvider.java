package dev.aniclock;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.util.LruCache;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;

/**
 * Stateless read-only ContentProvider that serves rendered pixel-art PNG frames to the home screen
 * launcher's {@code AppWidgetHostView}. Serving URIs instead of raw bitmaps keeps RemoteViews IPC
 * tiny even for 16-frame {@code ViewFlipper} animations and survives app process restarts cleanly.
 */
public final class WidgetFrameProvider extends ContentProvider {
    static final String PATH_FRAME = "frame";
    private static final LruCache<String, byte[]> PNG_CACHE = new LruCache<>(64);

    static String authority() {
        return BuildConfig.APPLICATION_ID + ".widget";
    }

    static Uri buildUri(String timeText, Config cfg, int widthPx, int heightPx, int timeMs) {
        return new Uri.Builder()
                .scheme("content")
                .authority(authority())
                .appendPath(PATH_FRAME)
                .appendQueryParameter("t", sanitizeTime(timeText))
                .appendQueryParameter("st", String.valueOf(cfg.style))
                .appendQueryParameter("sz", String.valueOf(cfg.sizePct))
                .appendQueryParameter("sp", String.valueOf(cfg.spacingPct))
                .appendQueryParameter("ti", cfg.tint ? "1" : "0")
                .appendQueryParameter("tc", String.format(Locale.ROOT, "%06x", cfg.tintColor & 0xFFFFFF))
                .appendQueryParameter("w", String.valueOf(widthPx))
                .appendQueryParameter("h", String.valueOf(heightPx))
                .appendQueryParameter("ms", String.valueOf(Math.max(0, timeMs)))
                .build();
    }

    @Override public boolean onCreate() {
        return true;
    }

    @Override public String getType(Uri uri) {
        return uri != null && ("/" + PATH_FRAME).equals(uri.getPath()) ? "image/png" : null;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (uri == null || mode == null || !mode.equals("r") || !("/" + PATH_FRAME).equals(uri.getPath())) {
            throw new FileNotFoundException("Unsupported widget frame request");
        }
        Context ctx = getContext();
        if (ctx == null) throw new FileNotFoundException("Provider context unavailable");

        byte[] png = renderOrCached(ctx, uri);
        if (png == null || png.length == 0) {
            throw new FileNotFoundException("Failed to render widget frame");
        }
        return openPipeHelper(uri, "image/png", null, png, (output, u, mimeType, opts, data) -> {
            try (FileOutputStream fos = new FileOutputStream(output.getFileDescriptor())) {
                fos.write(data);
            } catch (IOException ignored) {
                // launcher closed pipe early
            }
        });
    }

    static byte[] renderOrCached(Context ctx, Uri uri) {
        String key = uri.getQuery();
        if (key != null) {
            synchronized (PNG_CACHE) {
                byte[] cached = PNG_CACHE.get(key);
                if (cached != null) return cached;
            }
        }
        String timeText = sanitizeTime(uri.getQueryParameter("t"));
        int style = parseInt(uri.getQueryParameter("st"), Config.STYLE_ANIMATED);
        int sizePct = parseInt(uri.getQueryParameter("sz"), Config.SIZE_DEFAULT);
        int spacingPct = parseInt(uri.getQueryParameter("sp"), 90);
        boolean tint = "1".equals(uri.getQueryParameter("ti"));
        int tintColor = parseHexColor(uri.getQueryParameter("tc"), Config.SWATCHES[1]);
        int widthPx = parseInt(uri.getQueryParameter("w"), 420);
        int heightPx = parseInt(uri.getQueryParameter("h"), 180);
        int timeMs = Math.max(0, Math.min(60000, parseInt(uri.getQueryParameter("ms"), 0)));

        byte[] png = WidgetRenderer.renderPng(ctx, timeText, style, sizePct, spacingPct,
                tint, tintColor, widthPx, heightPx, timeMs);
        if (png != null && key != null) {
            synchronized (PNG_CACHE) {
                PNG_CACHE.put(key, png);
            }
        }
        return png;
    }

    static String sanitizeTime(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), 10));
        for (int i = 0; i < raw.length() && sb.length() < 10; i++) {
            char c = raw.charAt(i);
            if ((c >= '0' && c <= '9') || c == ':' || c == '.') sb.append(c);
        }
        return sb.toString();
    }

    private static int parseInt(String s, int fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int parseHexColor(String s, int fallback) {
        if (s == null || s.length() != 6) return fallback;
        try {
            return 0xFF000000 | (int) (Long.parseLong(s, 16) & 0xFFFFFF);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    @Override public Cursor query(Uri uri, String[] p, String s, String[] sa, String so) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] sa) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] sa) { throw new UnsupportedOperationException(); }
}
