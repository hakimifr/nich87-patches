package app.voidhack.extension.applemusic.lyrics;

import android.animation.TimeInterpolator;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewPropertyAnimator;

/**
 * Runtime hook wired by {@code LyricsLineStaggerPatch} to enhance Apple Music's
 * lyrics RecyclerView move animations with configurable line stagger, duration, and spring bounce.
 */
public final class LyricsLineStagger {
    private static final String PREFS_NAME = "voidhack_lyrics_stagger";
    private static final String ENABLED = "enabled";
    private static final String STEP_MS = "step_ms";
    private static final String DURATION_PERCENT = "duration_percent";
    private static final String BOUNCE_PERCENT = "bounce_percent";

    private static volatile Boolean cachedEnabled;
    private static volatile Integer cachedStepMs;
    private static volatile Integer cachedDurationPercent;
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

    public static int getDurationPercent(Context context) {
        Integer cached = cachedDurationPercent;
        if (cached != null) return cached;
        int value = context == null
                ? LyricsLineStaggerPolicy.DEFAULT_DURATION_PERCENT
                : LyricsLineStaggerPolicy.clampDurationPercent(
                        prefs(context).getInt(DURATION_PERCENT, LyricsLineStaggerPolicy.DEFAULT_DURATION_PERCENT));
        cachedDurationPercent = value;
        return value;
    }

    public static void setDurationPercent(Context context, int percent) {
        int clamped = LyricsLineStaggerPolicy.clampDurationPercent(percent);
        cachedDurationPercent = clamped;
        if (context != null) {
            prefs(context).edit().putInt(DURATION_PERCENT, clamped).apply();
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
        setDurationPercent(context, LyricsLineStaggerPolicy.DEFAULT_DURATION_PERCENT);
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
        int durationPercent = getDurationPercent(context);
        int bouncePercent = getBouncePercent(context);
        animator.setDuration(LyricsLineStaggerPolicy.scaledDurationMs(baseDuration, durationPercent));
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
