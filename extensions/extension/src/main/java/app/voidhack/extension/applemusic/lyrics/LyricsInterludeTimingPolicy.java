package app.voidhack.extension.applemusic.lyrics;

/**
 * Pure-JVM delay calculation for preventing early line cutoffs before interlude dots.
 */
public final class LyricsInterludeTimingPolicy {
    static final long MAX_DELAY_MS = 1000L;

    private LyricsInterludeTimingPolicy() {}

    public static long delayForInterlude(boolean isEmptyLineEvent, int suggestedLineOffsetMs) {
        if (!isEmptyLineEvent || suggestedLineOffsetMs >= 0) {
            return 0L;
        }
        return Math.min(MAX_DELAY_MS, -(long) suggestedLineOffsetMs);
    }
}
