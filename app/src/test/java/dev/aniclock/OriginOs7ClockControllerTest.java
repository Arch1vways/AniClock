package dev.aniclock;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.KeyguardManager;
import android.appwidget.AppWidgetHostView;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import android.util.TypedValue;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

/** OriginOS 7 specific regressions: DOF two-layer clocks, Vivo material/glass clearing, S2 stacked time, WidgetContainer. */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 35)
public final class OriginOs7ClockControllerTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void hiddenDofLayerNeverBlanksVisibleClockAndClearsOriginOs7Material() throws Exception {
        ClockController.modulePath = TestGifs.fakeApk(tmp.getRoot()).getPath();
        Activity a = Robolectric.buildActivity(Activity.class).setup().get();
        shadowOf(a.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        ConfigStore.ensure(a);
        ConfigStore.update(a, new dev.aniclock.Config());

        FrameLayout host = new FrameLayout(a);
        host.setBackgroundColor(Color.BLACK);

        // Simulate OriginOS 7 DOF container appearing BEFORE the visible clock container with alpha = 0f (VISIBLE).
        LinearLayout dofContainer = new LinearLayout(a);
        dofContainer.setId(View.generateViewId());
        dofContainer.setOrientation(LinearLayout.VERTICAL);
        dofContainer.setAlpha(0f);
        FakeVivoMaterialTextView dofHour = clockView(a, "12");
        FakeVivoMaterialTextView dofMin = clockView(a, "34");
        dofContainer.addView(dofHour);
        dofContainer.addView(dofMin);

        LinearLayout baseContainer = new LinearLayout(a);
        baseContainer.setOrientation(LinearLayout.VERTICAL);
        FakeVivoMaterialTextView baseHour = clockView(a, "12");
        FakeVivoMaterialTextView baseMin = clockView(a, "34");
        baseHour.setShadowLayer(8f, 0f, 4f, Color.BLACK);
        baseContainer.addView(baseHour);
        baseContainer.addView(baseMin);

        host.addView(dofContainer, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        host.addView(baseContainer, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        a.setContentView(host);
        ShadowLooper.idleMainLooper();

        ClockController.attach(host, true);
        AppTest.waitFor(() -> hasNonZeroReplacementSpan(baseHour));

        // Base hour must get AniSpan (non-zero width) rather than BlankSpan, and minute must be blanked.
        assertTrue("visible base hour gets AniSpan", hasNonZeroReplacementSpan(baseHour));
        assertTrue("base minute gets BlankSpan", hasZeroReplacementSpan(baseMin));
        assertTrue("OriginOS 7 material cleared on primary", baseHour.materialCleared);
        assertTrue("OriginOS 7 liquid glass cleared on primary", baseHour.liquidGlassCleared);
        assertEquals("OriginOS 7 rim light cleared", 0, baseHour.rimLightState);
        assertFalse("OriginOS 7 hardware damage layer disabled", baseHour.damageHwLayer);
        assertEquals("clock shadow cleared", 0f, baseHour.getShadowRadius(), 0f);
        assertTrue("tracked primary check", ClockController.isTrackedPrimary(baseHour));

        // Visible base clock actually draws pixels onto the host canvas!
        Bitmap bmp = Bitmap.createBitmap(Math.max(1, host.getWidth()), Math.max(1, host.getHeight()), Bitmap.Config.ARGB_8888);
        host.draw(new Canvas(bmp));
        boolean foundGlyphPixel = false;
        for (int y = 0; y < bmp.getHeight() && !foundGlyphPixel; y += 2) {
            for (int x = 0; x < bmp.getWidth(); x += 2) {
                if ((bmp.getPixel(x, y) & 0xFFFFFF) == 0x3366CC) {
                    foundGlyphPixel = true;
                    break;
                }
            }
        }
        assertTrue("AniClock rendered visible glyph pixels on lock screen", foundGlyphPixel);

        a.getWindowManager().removeViewImmediate(a.getWindow().getDecorView());
    }

    @Test public void stackedS2TimeFormatMatchesAndStaysTracked() throws Exception {
        ClockController.modulePath = TestGifs.fakeApk(tmp.getRoot()).getPath();
        Activity a = Robolectric.buildActivity(Activity.class).setup().get();
        shadowOf(a.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        ConfigStore.ensure(a);
        ConfigStore.update(a, new dev.aniclock.Config());

        FrameLayout host = new FrameLayout(a);
        FakeVivoMaterialTextView s2 = clockView(a, "12\n34");
        host.addView(s2, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        a.setContentView(host);
        ShadowLooper.idleMainLooper();

        ClockController.attach(host, true);
        AppTest.waitFor(() -> hasNonZeroReplacementSpan(s2));

        // Trigger another scan tick and ensure S2 stays recognized and doesn't release.
        ShadowLooper.idleMainLooper(3500, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertTrue("S2 stays replaced after multiple scan ticks", hasNonZeroReplacementSpan(s2));
        a.getWindowManager().removeViewImmediate(a.getWindow().getDecorView());
    }

    @Test public void digitSetDuplicateHasIndependentSlots() throws Exception {
        DigitSet first = DigitSet.load(ModuleAssets.ofApk(TestGifs.fakeApk(tmp.getRoot()).getPath()), dev.aniclock.Config.STYLE_STATIC);
        assertTrue(first.isComplete());
        DigitSet second = first.duplicate();
        assertTrue(second.isComplete());
        assertNotSame(first.glyph(0, '1'), second.glyph(0, '1'));
        first.release();
        second.release();
    }

    @Test public void originOs7WidgetContainerIsPushedByTranslationY() throws Exception {
        ClockController.modulePath = TestGifs.fakeApk(tmp.getRoot()).getPath();
        Activity a = Robolectric.buildActivity(Activity.class).setup().get();
        shadowOf(a.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        ConfigStore.ensure(a);
        dev.aniclock.Config cfg = new dev.aniclock.Config();
        cfg.sizePct = 220;
        ConfigStore.update(a, cfg);

        FrameLayout host = new FrameLayout(a);
        FakeVivoMaterialTextView clock = clockView(a, "10:08");
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        clp.topMargin = 100;
        host.addView(clock, clp);

        WidgetContainer wrapper = new WidgetContainer(a);
        wrapper.setClipChildren(false);
        FrameLayout blurLayer = new FrameLayout(a);
        AppWidgetHostView cell = new AppWidgetHostView(a);
        blurLayer.addView(cell, new FrameLayout.LayoutParams(160, 80));
        blurLayer.setTranslationY(180f);
        wrapper.addView(blurLayer, new FrameLayout.LayoutParams(160, 80));
        host.addView(wrapper, new FrameLayout.LayoutParams(360, 70));

        a.setContentView(host);
        ShadowLooper.idleMainLooper();

        ClockController.attach(host, true);
        AppTest.waitFor(() -> {
            host.getViewTreeObserver().dispatchOnPreDraw();
            return wrapper.getTranslationY() > 0f;
        });
        assertTrue("OriginOS 7 WidgetContainer shifted below AniClock", wrapper.getTranslationY() > 0f);
        a.getWindowManager().removeViewImmediate(a.getWindow().getDecorView());
    }

    private static FakeVivoMaterialTextView clockView(Context c, String text) {
        FakeVivoMaterialTextView tv = new FakeVivoMaterialTextView(c);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 72);
        return tv;
    }

    private static boolean hasNonZeroReplacementSpan(TextView tv) {
        CharSequence cs = tv.getText();
        if (!(cs instanceof Spanned)) return false;
        ReplacementSpan[] spans = ((Spanned) cs).getSpans(0, cs.length(), ReplacementSpan.class);
        return spans.length == 1 && spans[0].getSize(tv.getPaint(), cs, 0, cs.length(), null) > 0;
    }

    private static boolean hasZeroReplacementSpan(TextView tv) {
        CharSequence cs = tv.getText();
        if (!(cs instanceof Spanned)) return false;
        ReplacementSpan[] spans = ((Spanned) cs).getSpans(0, cs.length(), ReplacementSpan.class);
        return spans.length == 1 && spans[0].getSize(tv.getPaint(), cs, 0, cs.length(), null) == 0;
    }

    public static final class FakeVivoMaterialTextView extends TextView {
        boolean materialCleared;
        boolean liquidGlassCleared;
        int rimLightState = 3;
        boolean damageHwLayer = true;

        FakeVivoMaterialTextView(Context context) {
            super(context);
        }

        public void clearMaterial() { materialCleared = true; }
        public void clearLiquidGlassEffect() { liquidGlassCleared = true; }
        public void setLiquidGlassRimLight(int state) { rimLightState = state; }
        public void setMaterialDamageHardwareLayer(boolean enabled) { damageHwLayer = enabled; }
    }

    private static final class WidgetContainer extends FrameLayout {
        WidgetContainer(Context context) { super(context); }
    }
}
