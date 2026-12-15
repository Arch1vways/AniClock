package dev.aniclock;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.view.View;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public final class AodDatePositionTest {

    @Test public void isAodViewDetectsAodAndNightPearlViews() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        assertTrue(ClockController.isAodView(new FakeAodKeyguardViewContainer(activity)));
        assertTrue(ClockController.isAodView(new FakeNightPearlContainer(activity)));
        assertFalse(ClockController.isAodView(new View(activity)));
    }

    @Test public void aodStateTracksTransitions() {
        ClockController.onAodStateChanged(true);
        assertTrue(ClockController.inAod);
        ClockController.onAodStateChanged(false);
        assertFalse(ClockController.inAod);
    }

    private static final class FakeAodKeyguardViewContainer extends View {
        FakeAodKeyguardViewContainer(Activity a) { super(a); }
    }

    private static final class FakeNightPearlContainer extends View {
        FakeNightPearlContainer(Activity a) { super(a); }
    }
}
