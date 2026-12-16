package dev.aniclock;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.widget.RemoteViews;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/** Tests for the AniClock home screen widget: GIF frame decoding, rendering, tinting, provider & RemoteViews. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = {31, 35})
public final class WidgetTest {

    @Test public void gifFramesDecodesAllAnimatedAndStaticAssets() {
        Context c = RuntimeEnvironment.getApplication();
        for (int i = 0; i < Digits.REQUIRED; i++) {
            char ch = i < 10 ? (char) ('0' + i) : ':';
            GifFrames anim = WidgetRenderer.loadGlyph(c, dev.aniclock.Config.STYLE_ANIMATED, ch);
            assertNotNull("animated " + ch, anim);
            assertTrue("animated frame count for " + ch, anim.frames.size() >= (ch == ':' ? 1 : 6));
            assertNotNull("frameAt 0", anim.frameAt(0));
            assertNotNull("frameAt 1600", anim.frameAt(1600));
            assertTrue("has visible pixels for " + ch, hasOpaquePixel(anim.frameAt(0)));

            GifFrames stat = WidgetRenderer.loadGlyph(c, dev.aniclock.Config.STYLE_STATIC, ch);
            assertNotNull("static " + ch, stat);
            assertEquals(1, stat.frames.size());
            assertTrue("static has visible pixels for " + ch, hasOpaquePixel(stat.frameAt(0)));
        }
    }

    @Test public void animatedFramesActuallyAnimateAcrossTimestamps() {
        Context c = RuntimeEnvironment.getApplication();
        GifFrames zero = WidgetRenderer.loadGlyph(c, dev.aniclock.Config.STYLE_ANIMATED, '0');
        assertNotNull(zero);
        Bitmap f0 = zero.frameAt(0);
        Bitmap fLater = zero.frameAt(1600);
        assertFalse("animated digit changes frame over time", bitmapsEqual(f0, fLater));
    }

    @Test public void widgetRendererSupportsSpacingAndMonochromeTint() {
        Context c = RuntimeEnvironment.getApplication();
        Bitmap plain = WidgetRenderer.render(c, "10:08", dev.aniclock.Config.STYLE_ANIMATED,
                140, 90, false, 0xFF00FF00, 420, 180, 0);
        Bitmap tinted = WidgetRenderer.render(c, "10:08", dev.aniclock.Config.STYLE_ANIMATED,
                140, 90, true, 0xFF00FF00, 420, 180, 0);
        assertTrue("plain has visible pixels", hasOpaquePixel(plain));
        assertTrue("tinted has visible pixels", hasOpaquePixel(tinted));
        assertFalse("tint changes rendered pixels", bitmapsEqual(plain, tinted));

        // Pure green monochrome tint should keep red and blue channels at 0 on tinted pixels.
        int greenPixels = 0;
        for (int y = 0; y < tinted.getHeight(); y += 2) {
            for (int x = 0; x < tinted.getWidth(); x += 2) {
                int px = tinted.getPixel(x, y);
                if (Color.alpha(px) > 200 && Color.green(px) > 40) {
                    assertTrue("red channel suppressed by green tint", Color.red(px) <= 2);
                    assertTrue("blue channel suppressed by green tint", Color.blue(px) <= 2);
                    greenPixels++;
                }
            }
        }
        assertTrue("found green-tinted pixels", greenPixels > 20);
        plain.recycle();
        tinted.recycle();
    }

    @Test public void widgetFrameProviderBuildsAndRendersValidPng() {
        Context c = RuntimeEnvironment.getApplication();
        dev.aniclock.Config cfg = new dev.aniclock.Config();
        cfg.style = dev.aniclock.Config.STYLE_ANIMATED;
        cfg.sizePct = 180;
        cfg.spacingPct = 85;
        cfg.tint = true;
        cfg.tintColor = 0xFFACFFC4;

        Uri uri = WidgetFrameProvider.buildUri("12:34", cfg, 1080, 480, 400);
        assertEquals(BuildConfig.APPLICATION_ID + ".widget", uri.getAuthority());
        byte[] png = WidgetFrameProvider.renderOrCached(c, uri);
        assertNotNull(png);
        assertTrue("PNG bytes non-empty", png.length > 500);

        Bitmap decoded = BitmapFactory.decodeByteArray(png, 0, png.length);
        assertNotNull(decoded);
        assertEquals(1080, decoded.getWidth());
        assertEquals(480, decoded.getHeight());
        assertTrue(hasOpaquePixel(decoded));
        decoded.recycle();
    }

    @Test public void widgetProviderBuildsAnimatedAndStaticRemoteViews() {
        Context c = RuntimeEnvironment.getApplication();
        dev.aniclock.Config animCfg = new dev.aniclock.Config();
        animCfg.style = dev.aniclock.Config.STYLE_ANIMATED;
        animCfg.seconds = false;
        RemoteViews animRv = AniClockWidgetProvider.buildRemoteViews(c, animCfg, "06:15", 420, 180, null);
        assertEquals(R.layout.aniclock_widget_animated, animRv.getLayoutId());

        dev.aniclock.Config staticCfg = new dev.aniclock.Config();
        staticCfg.style = dev.aniclock.Config.STYLE_STATIC;
        staticCfg.seconds = false;
        RemoteViews staticRv = AniClockWidgetProvider.buildRemoteViews(c, staticCfg, "06:15", 420, 180, null);
        assertEquals(R.layout.aniclock_widget_static, staticRv.getLayoutId());

        dev.aniclock.Config secCfg = new dev.aniclock.Config();
        secCfg.style = dev.aniclock.Config.STYLE_ANIMATED;
        secCfg.seconds = true;
        RemoteViews secRv = AniClockWidgetProvider.buildRemoteViews(c, secCfg, "06:15:30", 420, 180, null);
        assertEquals(R.layout.aniclock_widget_static, secRv.getLayoutId());
    }

    private static boolean hasOpaquePixel(Bitmap b) {
        for (int y = 0; y < b.getHeight(); y += 2) {
            for (int x = 0; x < b.getWidth(); x += 2) {
                if (Color.alpha(b.getPixel(x, y)) > 128) return true;
            }
        }
        return false;
    }

    private static boolean bitmapsEqual(Bitmap a, Bitmap b) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) return false;
        for (int y = 0; y < a.getHeight(); y += 2) {
            for (int x = 0; x < a.getWidth(); x += 2) {
                if (a.getPixel(x, y) != b.getPixel(x, y)) return false;
            }
        }
        return true;
    }
}
