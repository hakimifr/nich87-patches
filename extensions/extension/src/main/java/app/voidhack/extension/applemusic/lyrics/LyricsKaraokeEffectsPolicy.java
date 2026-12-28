package app.voidhack.extension.applemusic.lyrics;

/**
 * Pure-JVM calculations for karaoke feather boldening and long-held word glow/lift.
 */
public final class LyricsKaraokeEffectsPolicy {
    public static final int MIN_FEATHER_WIDTH_PERCENT = 25;
    public static final int MAX_FEATHER_WIDTH_PERCENT = 300;
    public static final int DEFAULT_FEATHER_WIDTH_PERCENT = 100;
    public static final int FEATHER_WIDTH_STEP = 5;

    public static final int MIN_FEATHER_BOLD_PERCENT = 0;
    public static final int MAX_FEATHER_BOLD_PERCENT = 100;
    public static final int DEFAULT_FEATHER_BOLD_PERCENT = 55;
    public static final int FEATHER_BOLD_STEP = 5;

    public static final int MIN_GLOW_PERCENT = 100;
    public static final int MAX_GLOW_PERCENT = 250;
    public static final int DEFAULT_GLOW_PERCENT = 180;
    public static final int GLOW_STEP = 10;

    public static final int MIN_LIFT_PERCENT = 100;
    public static final int MAX_LIFT_PERCENT = 300;
    public static final int DEFAULT_LIFT_PERCENT = 180;
    public static final int LIFT_STEP = 10;

    // Android HWUI clamps/drops TextView setShadowLayer radii above 25 px.
    static final float MAX_HWUI_SHADOW_RADIUS_PX = 25.0f;

    private LyricsKaraokeEffectsPolicy() {}

    public static int clampFeatherWidthPercent(int percent) {
        return Math.max(MIN_FEATHER_WIDTH_PERCENT, Math.min(MAX_FEATHER_WIDTH_PERCENT, percent));
    }

    public static float scaledFeatherWidthPx(float baseWidthPx, int widthPercent) {
        if (baseWidthPx <= 0.0f) return baseWidthPx;
        return baseWidthPx * (clampFeatherWidthPercent(widthPercent) / 100.0f);
    }

    public static int clampFeatherBoldPercent(int percent) {
        return Math.max(MIN_FEATHER_BOLD_PERCENT, Math.min(MAX_FEATHER_BOLD_PERCENT, percent));
    }

    public static int clampGlowPercent(int percent) {
        return Math.max(MIN_GLOW_PERCENT, Math.min(MAX_GLOW_PERCENT, percent));
    }

    public static int clampLiftPercent(int percent) {
        return Math.max(MIN_LIFT_PERCENT, Math.min(MAX_LIFT_PERCENT, percent));
    }

    /** Horizontal micro-offset in dp for the lit-only feather boldening pass. */
    public static float featherBoldOffsetDp(int percent) {
        int clamped = clampFeatherBoldPercent(percent);
        if (clamped == 0) return 0.0f;
        return 0.25f + 0.45f * (clamped / 100.0f);
    }

    /** Peak alpha (0..255) for the lit-only feather boldening pass. */
    public static int featherBoldAlpha(int percent) {
        int clamped = clampFeatherBoldPercent(percent);
        if (clamped == 0) return 0;
        return Math.min(255, Math.round(255.0f * (0.25f + 0.50f * (clamped / 100.0f))));
    }

    /** Preserves Apple Music's native shadow radius (clamped to HWUI's 25 px limit) so the glow gets brighter without turning blobby. */
    public static float glowRadiusPx(float baseRadiusPx, int glowPercent) {
        if (baseRadiusPx <= 0.0f) return 0.0f;
        return Math.min(MAX_HWUI_SHADOW_RADIUS_PX, baseRadiusPx);
    }

    /** Boosted shadow alpha (0..255) for long-held words (stock caps at ~128 / 50%). */
    public static int glowAlpha(int baseAlpha, int glowPercent) {
        if (baseAlpha <= 0) return 0;
        int clamped = clampGlowPercent(glowPercent);
        return Math.min(255, Math.round(baseAlpha * (clamped / 100.0f)));
    }

    static final int BG_LIT_ALPHA_BOOST = 0x1F;
    // Stay below LyricsKaraokeEffects.LIT_ALPHA_THRESHOLD (0xC0) so background fill never triggers lead-only feather boldening.
    static final int MAX_BG_LIT_ALPHA = 0xB0;

    /** Scaled vertical translationY target for long-held word lift. */
    public static float scaledLiftPx(float baseLiftPx, int liftPercent) {
        return baseLiftPx * (clampLiftPercent(liftPercent) / 100.0f);
    }

    /** Lightens background lyrics' lit fill alpha (e.g. #59ffffff -> #78ffffff) while keeping RGB unchanged. */
    public static int lightenedBgLitColor(int argb) {
        int alpha = (argb >>> 24) & 0xFF;
        if (alpha == 0) return argb;
        int boosted = Math.max(alpha, Math.min(MAX_BG_LIT_ALPHA, alpha + BG_LIT_ALPHA_BOOST));
        return (boosted << 24) | (argb & 0x00FFFFFF);
    }
}
