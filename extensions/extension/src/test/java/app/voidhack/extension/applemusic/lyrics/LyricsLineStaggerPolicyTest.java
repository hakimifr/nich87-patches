package app.voidhack.extension.applemusic.lyrics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LyricsLineStaggerPolicyTest {
    @Test
    public void forwardScrollCascadesLinesBelowAnchorAndKeepsActiveLineImmediate() {
        assertEquals(0L, LyricsLineStaggerPolicy.staggerDelayMs(3, 5, 750L, -120));
        assertEquals(0L, LyricsLineStaggerPolicy.staggerDelayMs(5, 5, 750L, -120));

        long prev = 0L;
        for (int offset = 1; offset <= LyricsLineStaggerPolicy.MAX_STAGGER_LINES; offset++) {
            long delay = LyricsLineStaggerPolicy.staggerDelayMs(5 + offset, 5, 750L, -120);
            assertTrue("Expected strictly increasing delay at offset " + offset, delay > prev);
            prev = delay;
        }
        assertEquals(prev, LyricsLineStaggerPolicy.staggerDelayMs(5 + LyricsLineStaggerPolicy.MAX_STAGGER_LINES + 3, 5, 750L, -120));
        assertTrue("Expected clearly perceptible default stagger spread, got " + prev, prev >= 350L && prev <= 480L);
    }

    @Test
    public void fasterTempoAndCustomStepScaleStaggerProportionally() {
        long slow = LyricsLineStaggerPolicy.staggerDelayMs(8, 5, 750L, -100, 75);
        long fast = LyricsLineStaggerPolicy.staggerDelayMs(8, 5, 480L, -100, 75);
        long wider = LyricsLineStaggerPolicy.staggerDelayMs(8, 5, 750L, -100, 120);
        assertTrue(fast < slow);
        assertTrue(fast >= Math.round(slow * 0.60f) - 1);
        assertTrue(wider > slow);
    }

    @Test
    public void lowerScrollSpeedSlowsDownDefaultGlide() {
        assertEquals(1071L, LyricsLineStaggerPolicy.scaledDurationMs(750L, LyricsLineStaggerPolicy.DEFAULT_SCROLL_SPEED_PERCENT));
        assertEquals(1875L, LyricsLineStaggerPolicy.scaledDurationMs(750L, LyricsLineStaggerPolicy.MIN_SCROLL_SPEED_PERCENT));
        assertEquals(750L, LyricsLineStaggerPolicy.scaledDurationMs(750L, 100));
        assertEquals(600L, LyricsLineStaggerPolicy.scaledDurationMs(750L, LyricsLineStaggerPolicy.MAX_SCROLL_SPEED_PERCENT));
    }

    @Test
    public void backwardScrollRadiatesFromAnchorAndZeroDeltaDisablesStagger() {
        assertEquals(0L, LyricsLineStaggerPolicy.staggerDelayMs(5, 5, 750L, 120));
        assertEquals(
                LyricsLineStaggerPolicy.staggerDelayMs(7, 5, 750L, 120),
                LyricsLineStaggerPolicy.staggerDelayMs(3, 5, 750L, 120)
        );
        assertEquals(0L, LyricsLineStaggerPolicy.staggerDelayMs(8, 5, 750L, 0));
        assertEquals(0L, LyricsLineStaggerPolicy.staggerDelayMs(8, -1, 750L, -120));
    }

    @Test
    public void springCurveRespectsZeroDefaultAndMaxBounce() {
        assertEquals(0.0f, LyricsLineStaggerPolicy.springProgress(0.0f, 0), 1e-6f);
        assertEquals(1.0f, LyricsLineStaggerPolicy.springProgress(1.0f, 0), 1e-6f);
        float maxZero = peakOf(0);
        float maxDefault = peakOf(LyricsLineStaggerPolicy.DEFAULT_BOUNCE_PERCENT);
        float maxStrong = peakOf(100);

        assertTrue("Zero bounce should not overshoot, got " + maxZero, maxZero <= 1.0001f);
        assertTrue("Default bounce should be subtle (2%-6%), got " + maxDefault, maxDefault > 1.02f && maxDefault < 1.06f);
        assertTrue("Max bounce should overshoot more than default, got " + maxStrong, maxStrong > maxDefault + 0.05f && maxStrong < 1.20f);
    }

    @Test
    public void bounceAppliesToActiveAndIncomingRowsOnly() {
        assertFalse(LyricsLineStaggerPolicy.shouldBounce(4, 5, -120));
        assertTrue(LyricsLineStaggerPolicy.shouldBounce(5, 5, -120));
        assertTrue(LyricsLineStaggerPolicy.shouldBounce(8, 5, -120));
        assertTrue(LyricsLineStaggerPolicy.shouldBounce(4, 5, 120));
        assertFalse(LyricsLineStaggerPolicy.shouldBounce(6, -1, -120));
        assertFalse(LyricsLineStaggerPolicy.shouldBounce(6, 5, 0));
    }

    private static float peakOf(int bouncePercent) {
        float max = 0.0f;
        for (int i = 1; i <= 200; i++) {
            float v = LyricsLineStaggerPolicy.springProgress(i / 200.0f, bouncePercent);
            if (v > max) max = v;
        }
        return max;
    }
}
