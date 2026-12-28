package app.voidhack.extension.applemusic.lyrics;

import android.animation.TimeInterpolator;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewPropertyAnimator;

/**
 * Runtime hook wired by {@code LyricsLineStaggerPatch} to enhance Apple Music's
 * lyrics RecyclerView move animations with configurable scroll speed, line stagger, and spring bounce.
 */
public final class LyricsLineStagger {
    private static final String PREFS_NAME = "voidhack_lyrics_stagger";
    private static final String ENABLED = "enabled";
    private static final String STEP_MS = "step_ms";
    private static final String SCROLL_SPEED_PERCENT = "scroll_speed_percent";
    private static final String BOUNCE_PERCENT = "bounce_percent";

    private static volatile Boolean cachedEnabled;
    private static volatile Integer cachedStepMs;
    private static volatile Integer cachedScrollSpeedPercent;
    private static volatile Integer cachedBouncePercent;
    private static volatile int cachedInterpolatorBounce = -1;
    private static volatile TimeInterpolator cachedInterpolator;

    private LyricsLineStagger() {}

    public static boolean isEnabled(Context context) {
        Boolean cached = cachedEnabled;
        if (cached != null) return cached;
        if (context == null) return true;
        boolean enabled = prefs(context).getBoolean(ENABLED, true);
        cachedEnabled = enabled;
        return enabled;
    }

    public static void setEnabled(Context context, boolean enabled) {
        cachedEnabled = enabled;
        if (context != null) {
            prefs(context).edit().putBoolean(ENABLED, enabled).apply();
        }
    }

    public static int getStepMs(Context context) {
        Integer cached = cachedStepMs;
        if (cached != null) return cached;
        int value = context == null
                ? LyricsLineStaggerPolicy.DEFAULT_STEP_MS
                : LyricsLineStaggerPolicy.clampStepMs(
                        prefs(context).getInt(STEP_MS, LyricsLineStaggerPolicy.DEFAULT_STEP_MS));
        cachedStepMs = value;
        return value;
    }

    public static void setStepMs(Context context, int stepMs) {
        int clamped = LyricsLineStaggerPolicy.clampStepMs(stepMs);
        cachedStepMs = clamped;
        if (context != null) {
            prefs(context).edit().putInt(STEP_MS, clamped).apply();
        }
    }

    public static int getScrollSpeedPercent(Context context) {
        Integer cached = cachedScrollSpeedPercent;
        if (cached != null) return cached;
        int value = context == null
                ? LyricsLineStaggerPolicy.DEFAULT_SCROLL_SPEED_PERCENT
                : LyricsLineStaggerPolicy.clampScrollSpeedPercent(
                        prefs(context).getInt(SCROLL_SPEED_PERCENT, LyricsLineStaggerPolicy.DEFAULT_SCROLL_SPEED_PERCENT));
        cachedScrollSpeedPercent = value;
        return value;
    }

    public static void setScrollSpeedPercent(Context context, int percent) {
        int clamped = LyricsLineStaggerPolicy.clampScrollSpeedPercent(percent);
        cachedScrollSpeedPercent = clamped;
        if (context != null) {
            prefs(context).edit().putInt(SCROLL_SPEED_PERCENT, clamped).apply();
        }
    }

    public static int getBouncePercent(Context context) {
        Integer cached = cachedBouncePercent;
        if (cached != null) return cached;
        int value = context == null
                ? LyricsLineStaggerPolicy.DEFAULT_BOUNCE_PERCENT
                : LyricsLineStaggerPolicy.clampBouncePercent(
                        prefs(context).getInt(BOUNCE_PERCENT, LyricsLineStaggerPolicy.DEFAULT_BOUNCE_PERCENT));
        cachedBouncePercent = value;
        return value;
    }

    public static void setBouncePercent(Context context, int percent) {
        int clamped = LyricsLineStaggerPolicy.clampBouncePercent(percent);
        cachedBouncePercent = clamped;
        if (context != null) {
            prefs(context).edit().putInt(BOUNCE_PERCENT, clamped).apply();
        }
    }

    public static void resetDefaults(Context context) {
        setStepMs(context, LyricsLineStaggerPolicy.DEFAULT_STEP_MS);
        setScrollSpeedPercent(context, LyricsLineStaggerPolicy.DEFAULT_SCROLL_SPEED_PERCENT);
        setBouncePercent(context, LyricsLineStaggerPolicy.DEFAULT_BOUNCE_PERCENT);
    }

    public static void applyMove(
            View view,
            ViewPropertyAnimator animator,
            int holderPos,
            int anchorPos,
            int deltaY) {
        if (view == null || animator == null) return;
        Context context = view.getContext();
        if (!isEnabled(context)) return;
        long baseDuration = animator.getDuration();
        int stepMs = getStepMs(context);
        int scrollSpeed = getScrollSpeedPercent(context);
        int bouncePercent = getBouncePercent(context);
        animator.setDuration(LyricsLineStaggerPolicy.scaledDurationMs(baseDuration, scrollSpeed));
        long delay = LyricsLineStaggerPolicy.staggerDelayMs(holderPos, anchorPos, baseDuration, deltaY, stepMs);
        animator.setStartDelay(delay);
        if (LyricsLineStaggerPolicy.shouldBounce(holderPos, anchorPos, deltaY)) {
            animator.setInterpolator(interpolatorFor(bouncePercent));
        }
    }

    private static TimeInterpolator interpolatorFor(int bouncePercent) {
        if (cachedInterpolatorBounce == bouncePercent && cachedInterpolator != null) {
            return cachedInterpolator;
        }
        final int bounce = bouncePercent;
        TimeInterpolator interp = t -> LyricsLineStaggerPolicy.springProgress(t, bounce);
        cachedInterpolator = interp;
        cachedInterpolatorBounce = bounce;
        return interp;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
