package app.voidhack.extension.applemusic.lyrics;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class LyricsInterludeTimingTest {
    @Test
    public void delaysOnlyEmptyLineEventsWithNegativeSuggestedOffset() {
        assertEquals(0L, LyricsInterludeTimingPolicy.delayForInterlude(false, -750));
        assertEquals(0L, LyricsInterludeTimingPolicy.delayForInterlude(true, 0));
        assertEquals(0L, LyricsInterludeTimingPolicy.delayForInterlude(true, 200));
        assertEquals(500L, LyricsInterludeTimingPolicy.delayForInterlude(true, -500));
        assertEquals(750L, LyricsInterludeTimingPolicy.delayForInterlude(true, -750));
        assertEquals(LyricsInterludeTimingPolicy.MAX_DELAY_MS, LyricsInterludeTimingPolicy.delayForInterlude(true, -2500));
    }
}
