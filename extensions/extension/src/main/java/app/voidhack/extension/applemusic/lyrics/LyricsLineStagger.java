package app.voidhack.extension.applemusic.lyrics;

import android.animation.TimeInterpolator;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewPropertyAnimator;

/**
 * Runtime hook wired by {@code LyricsLineStaggerPatch} to enhance Apple Music's
 * lyrics RecyclerView move animations with a clearer line cascade and subtle spring bounce.
 */
public final class LyricsLineStagger {
    private static final String PREFS_NAME = "voidhack_lyrics_stagger";
    private static final String ENABLED = "enabled";
    private static final TimeInterpolator SPRING_INTERPOLATOR = LyricsLineStaggerPolicy::springProgress;

    private static volatile Boolean cachedEnabled;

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

    public static void applyMove(
            View view,
            ViewPropertyAnimator animator,
            int holderPos,
            int anchorPos,
            int deltaY) {
        if (view == null || animator == null) return;
        if (!isEnabled(view.getContext())) return;
        long duration = animator.getDuration();
        long delay = LyricsLineStaggerPolicy.staggerDelayMs(holderPos, anchorPos, duration, deltaY);
        animator.setStartDelay(delay);
        if (LyricsLineStaggerPolicy.shouldBounce(holderPos, anchorPos, deltaY)) {
            animator.setInterpolator(SPRING_INTERPOLATOR);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
