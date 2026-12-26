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
        assertTrue("Expected clearly perceptible stagger spread", prev >= 250L && prev <= 350L);
    }

    @Test
    public void fasterTempoScalesStaggerProportionally() {
        long slow = LyricsLineStaggerPolicy.staggerDelayMs(8, 5, 750L, -100);
        long fast = LyricsLineStaggerPolicy.staggerDelayMs(8, 5, 480L, -100);
        assertTrue(fast < slow);
        assertTrue(fast >= Math.round(slow * 0.60f) - 1);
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
    public void springCurveHasExactEndpointsAndSubtleSingleOvershoot() {
        assertEquals(0.0f, LyricsLineStaggerPolicy.springProgress(0.0f), 1e-6f);
        assertEquals(1.0f, LyricsLineStaggerPolicy.springProgress(1.0f), 1e-6f);

        float max = 0.0f;
        float minAfterPeak = Float.MAX_VALUE;
        boolean passedPeak = false;
        float prev = 0.0f;
        for (int i = 1; i <= 200; i++) {
            float t = i / 200.0f;
            float v = LyricsLineStaggerPolicy.springProgress(t);
            if (v > max) max = v;
            if (passedPeak && v < minAfterPeak) minAfterPeak = v;
            if (v < prev && prev > 1.0f) passedPeak = true;
            prev = v;
        }
        assertTrue("Expected subtle overshoot between 2% and 7%, got " + max, max > 1.02f && max < 1.07f);
        assertTrue("Expected no secondary undershoot below 0.995, got " + minAfterPeak, minAfterPeak >= 0.995f);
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
}
