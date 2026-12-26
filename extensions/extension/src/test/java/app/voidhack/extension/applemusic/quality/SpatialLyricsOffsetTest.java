package app.voidhack.extension.applemusic.quality;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SpatialLyricsOffsetTest {
    @Test
    public void binauralEnablesSpatialOffsetEvenWhenNativeCodecIsNotAtmos() {
        SpatialLyricsOffset tracker = new SpatialLyricsOffset();
        Object processor = new Object();

        assertTrue(tracker.onNativeApply(processor, false, true));
        assertEquals(SpatialLyricsOffset.NO_CHANGE, tracker.syncBeforeProcess(processor, true));
    }

    @Test
    public void stereoKeepsOffsetDisabledWithoutExtraSync() {
        SpatialLyricsOffset tracker = new SpatialLyricsOffset();
        Object processor = new Object();

        assertEquals(SpatialLyricsOffset.NO_CHANGE, tracker.syncBeforeProcess(processor, false));
        assertFalse(tracker.onNativeApply(processor, false, false));
        assertEquals(SpatialLyricsOffset.NO_CHANGE, tracker.syncBeforeProcess(processor, false));
    }

    @Test
    public void midSongLyricsOpenOnBinauralAppliesOffsetOnFirstTickAndRevertsOnStereo() {
        SpatialLyricsOffset tracker = new SpatialLyricsOffset();
        Object processor = new Object();

        assertEquals(1, tracker.syncBeforeProcess(processor, true));
        assertEquals(SpatialLyricsOffset.NO_CHANGE, tracker.syncBeforeProcess(processor, true));
        assertEquals(0, tracker.syncBeforeProcess(processor, false));
        assertEquals(SpatialLyricsOffset.NO_CHANGE, tracker.syncBeforeProcess(processor, false));
    }

    @Test
    public void nativeDolbyAtmosRemainsEnabledWhenBinauralIsFalse() {
        SpatialLyricsOffset tracker = new SpatialLyricsOffset();
        Object processor = new Object();

        assertTrue(tracker.onNativeApply(processor, true, false));
        assertEquals(SpatialLyricsOffset.NO_CHANGE, tracker.syncBeforeProcess(processor, false));
        assertFalse(tracker.onNativeApply(processor, false, false));
    }
}
