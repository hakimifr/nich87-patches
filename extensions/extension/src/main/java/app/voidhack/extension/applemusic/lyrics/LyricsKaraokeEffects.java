package app.voidhack.extension.applemusic.lyrics;

import android.animation.Animator;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.graphics.Shader;
import android.view.View;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Runtime hooks wired by {@code LyricsKaraokeEffectsPatch} for iOS-style feather boldening
 * and configurable long-held word glow and lift.
 */
public final class LyricsKaraokeEffects {
    private static final String PREFS_NAME = "voidhack_lyrics_karaoke_effects";
    private static final String ENABLED = "enabled";
    private static final String FEATHER_WIDTH_PERCENT = "feather_width_percent";
    private static final String FEATHER_BOLD_PERCENT = "feather_bold_percent";
    private static final String GLOW_PERCENT = "glow_percent";
    private static final String LIFT_PERCENT = "lift_percent";
    private static final int LIT_ALPHA_THRESHOLD = 0xC0;

    private static volatile Context appContext;
    private static volatile Boolean cachedEnabled;
    private static volatile Integer cachedFeatherWidth;
    private static volatile Integer cachedFeatherBold;
    private static volatile Integer cachedGlow;
    private static volatile Integer cachedLift;

    private static final Paint MASK_PAINT = createMaskPaint();
    private static final Map<Object, Integer> BG_EMPHASIS_WORD_IDS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<View, Float> LIFT_BASE_BY_VIEW =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> CANCELLED_EMPHASIS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<View, Animator> ACTIVE_LIFT_SPRINGS =
            Collections.synchronizedMap(new WeakHashMap<>());

    public interface LineHost {
        void voidhackSuperDispatchDraw(Canvas canvas);
        List<?> voidhackMasks();
    }

    public interface MaskInfo {
        Rect voidhackMaskRect();
        int[] voidhackMaskColors();
        float[] voidhackMaskStops();
    }

    private LyricsKaraokeEffects() {}

    private static Paint createMaskPaint() {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        return paint;
    }

    public static void captureContext(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
        }
    }

    public static int getFeatherWidthPercent(Context context) {
        Integer cached = cachedFeatherWidth;
        if (cached != null) return cached;
        Context ctx = context != null ? context : appContext;
        int value = ctx == null
                ? LyricsKaraokeEffectsPolicy.DEFAULT_FEATHER_WIDTH_PERCENT
                : LyricsKaraokeEffectsPolicy.clampFeatherWidthPercent(
                        prefs(ctx).getInt(FEATHER_WIDTH_PERCENT, LyricsKaraokeEffectsPolicy.DEFAULT_FEATHER_WIDTH_PERCENT));
        if (ctx != null) cachedFeatherWidth = value;
        return value;
    }

    public static void setFeatherWidthPercent(Context context, int percent) {
        int clamped = LyricsKaraokeEffectsPolicy.clampFeatherWidthPercent(percent);
        cachedFeatherWidth = clamped;
        if (context != null) {
            captureContext(context);
            prefs(context).edit().putInt(FEATHER_WIDTH_PERCENT, clamped).apply();
        }
    }

    public static float featherWidth(float baseWidthPx) {
        Context ctx = appContext;
        if (!isEnabled(ctx)) return baseWidthPx;
        return LyricsKaraokeEffectsPolicy.scaledFeatherWidthPx(baseWidthPx, getFeatherWidthPercent(ctx));
    }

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

    public static int getFeatherBoldPercent(Context context) {
        Integer cached = cachedFeatherBold;
        if (cached != null) return cached;
        int value = context == null
                ? LyricsKaraokeEffectsPolicy.DEFAULT_FEATHER_BOLD_PERCENT
                : LyricsKaraokeEffectsPolicy.clampFeatherBoldPercent(
                        prefs(context).getInt(FEATHER_BOLD_PERCENT, LyricsKaraokeEffectsPolicy.DEFAULT_FEATHER_BOLD_PERCENT));
        cachedFeatherBold = value;
        return value;
    }

    public static void setFeatherBoldPercent(Context context, int percent) {
        int clamped = LyricsKaraokeEffectsPolicy.clampFeatherBoldPercent(percent);
        cachedFeatherBold = clamped;
        if (context != null) {
            prefs(context).edit().putInt(FEATHER_BOLD_PERCENT, clamped).apply();
        }
    }

    public static int getGlowPercent(Context context) {
        Integer cached = cachedGlow;
        if (cached != null) return cached;
        int value = context == null
                ? LyricsKaraokeEffectsPolicy.DEFAULT_GLOW_PERCENT
                : LyricsKaraokeEffectsPolicy.clampGlowPercent(
                        prefs(context).getInt(GLOW_PERCENT, LyricsKaraokeEffectsPolicy.DEFAULT_GLOW_PERCENT));
        cachedGlow = value;
        return value;
    }

    public static void setGlowPercent(Context context, int percent) {
        int clamped = LyricsKaraokeEffectsPolicy.clampGlowPercent(percent);
        cachedGlow = clamped;
        if (context != null) {
            prefs(context).edit().putInt(GLOW_PERCENT, clamped).apply();
        }
    }

    public static int getLiftPercent(Context context) {
        Integer cached = cachedLift;
        if (cached != null) return cached;
        int value = context == null
                ? LyricsKaraokeEffectsPolicy.DEFAULT_LIFT_PERCENT
                : LyricsKaraokeEffectsPolicy.clampLiftPercent(
                        prefs(context).getInt(LIFT_PERCENT, LyricsKaraokeEffectsPolicy.DEFAULT_LIFT_PERCENT));
        cachedLift = value;
        return value;
    }

    public static void setLiftPercent(Context context, int percent) {
        int clamped = LyricsKaraokeEffectsPolicy.clampLiftPercent(percent);
        cachedLift = clamped;
        if (context != null) {
            prefs(context).edit().putInt(LIFT_PERCENT, clamped).apply();
        }
    }

    public static void resetDefaults(Context context) {
        setFeatherWidthPercent(context, LyricsKaraokeEffectsPolicy.DEFAULT_FEATHER_WIDTH_PERCENT);
        setFeatherBoldPercent(context, LyricsKaraokeEffectsPolicy.DEFAULT_FEATHER_BOLD_PERCENT);
        setGlowPercent(context, LyricsKaraokeEffectsPolicy.DEFAULT_GLOW_PERCENT);
        setLiftPercent(context, LyricsKaraokeEffectsPolicy.DEFAULT_LIFT_PERCENT);
    }

    public static void drawFeatherBoldPass(LineHost host, Canvas canvas) {
        if (!(host instanceof View view) || canvas == null) return;
        Context context = view.getContext();
        if (!isEnabled(context)) return;
        int strength = getFeatherBoldPercent(context);
        if (strength <= 0) return;

        List<?> masks = host.voidhackMasks();
        if (masks == null || masks.isEmpty()) return;

        boolean hasLitMask = false;
        for (int i = 0; i < masks.size(); i++) {
            Object item = masks.get(i);
            if (!(item instanceof MaskInfo info)) continue;
            int[] colors = info.voidhackMaskColors();
            if (colors != null && hasLitStop(colors)) {
                hasLitMask = true;
                break;
            }
        }
        if (!hasLitMask) return;

        int width = view.getWidth();
        int height = view.getHeight();
        if (width <= 0 || height <= 0) return;

        float dx = LyricsKaraokeEffectsPolicy.featherBoldOffsetDp(strength)
                * view.getResources().getDisplayMetrics().density;
        int peakAlpha = LyricsKaraokeEffectsPolicy.featherBoldAlpha(strength);
        if (dx <= 0.0f || peakAlpha <= 0) return;

        int layer = canvas.saveLayer(0.0f, 0.0f, width, height, null);
        canvas.save();
        canvas.translate(dx, 0.0f);
        host.voidhackSuperDispatchDraw(canvas);
        canvas.restore();
        canvas.save();
        canvas.translate(-dx, 0.0f);
        host.voidhackSuperDispatchDraw(canvas);
        canvas.restore();

        for (int i = 0; i < masks.size(); i++) {
            Object item = masks.get(i);
            if (!(item instanceof MaskInfo info)) continue;
            Rect rect = info.voidhackMaskRect();
            int[] colors = info.voidhackMaskColors();
            if (rect == null || colors == null || colors.length < 2
                    || rect.left >= rect.right || rect.top >= rect.bottom) {
                continue;
            }
            int[] boldColors = new int[colors.length];
            for (int c = 0; c < colors.length; c++) {
                int alpha = colors[c] >>> 24;
                boldColors[c] = alpha >= LIT_ALPHA_THRESHOLD ? (peakAlpha << 24) : 0;
            }
            float[] stops = info.voidhackMaskStops();
            MASK_PAINT.setAlpha(255);
            MASK_PAINT.setShader(new LinearGradient(
                    0.0f, rect.top, width, rect.top, boldColors, stops, Shader.TileMode.CLAMP));
            canvas.drawRect(rect, MASK_PAINT);
        }
        canvas.restoreToCount(layer);
    }

    public static void applyLongWordShadow(TextView view, float radius, float dx, float dy, int color) {
        if (view == null) return;
        Context context = view.getContext();
        if (!isEnabled(context)) {
            view.setShadowLayer(radius, dx, dy, color);
            return;
        }
        int glowPercent = getGlowPercent(context);
        if (glowPercent == 100) {
            view.setShadowLayer(radius, dx, dy, color);
            return;
        }
        float boostedRadius = LyricsKaraokeEffectsPolicy.glowRadiusPx(radius, glowPercent);
        int boostedAlpha = LyricsKaraokeEffectsPolicy.glowAlpha(Color.alpha(color), glowPercent);
        int boostedColor = Color.argb(boostedAlpha, Color.red(color), Color.green(color), Color.blue(color));
        view.setShadowLayer(boostedRadius, dx, dy, boostedColor);
    }

    public static float longWordLift(View view, float baseLiftPx) {
        if (view == null) return baseLiftPx;
        LIFT_BASE_BY_VIEW.put(view, baseLiftPx);
        if (!isEnabled(view.getContext())) return baseLiftPx;
        return LyricsKaraokeEffectsPolicy.scaledLiftPx(baseLiftPx, getLiftPercent(view.getContext()));
    }

    public static float stockLiftPx(View view) {
        if (view == null) return 0.0f;
        Float base = LIFT_BASE_BY_VIEW.get(view);
        return base != null ? base : 0.0f;
    }

    public static boolean shouldDropLongWordLift(View view) {
        return view != null && isEnabled(view.getContext()) && getLiftPercent(view.getContext()) > 100;
    }

    public static void markLongWordCancelled(Object listener) {
        if (listener != null) CANCELLED_EMPHASIS.put(listener, Boolean.TRUE);
    }

    public static boolean consumeLongWordCancelled(Object listener) {
        return listener != null && Boolean.TRUE.equals(CANCELLED_EMPHASIS.remove(listener));
    }

    public static void cancelLiftSprings(View[] views) {
        if (views == null) return;
        for (View view : views) {
            cancelLiftSpring(view);
        }
    }

    public static void cancelLiftSpring(View view) {
        if (view == null) return;
        Animator active = ACTIVE_LIFT_SPRINGS.remove(view);
        if (active != null) {
            try {
                active.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public static void registerLiftSpring(View view, Animator animator) {
        if (view == null || animator == null) return;
        Animator previous = ACTIVE_LIFT_SPRINGS.put(view, animator);
        if (previous != null && previous != animator) {
            try {
                previous.cancel();
            } catch (RuntimeException ignored) {
            }
        }
    }

    public static int bgLitColor(int argb) {
        Context ctx = appContext;
        if (!isEnabled(ctx)) return argb;
        return LyricsKaraokeEffectsPolicy.lightenedBgLitColor(argb);
    }

    public static boolean allowBgEmphasis(boolean isBg) {
        return !isBg || isEnabled(appContext);
    }

    public static Integer getBgEmphasisWordId(Object holder) {
        if (holder == null) return null;
        return BG_EMPHASIS_WORD_IDS.get(holder);
    }

    public static void setBgEmphasisWordId(Object holder, Integer wordId) {
        if (holder == null) return;
        if (wordId == null) {
            BG_EMPHASIS_WORD_IDS.remove(holder);
        } else {
            BG_EMPHASIS_WORD_IDS.put(holder, wordId);
        }
    }

    public static void clearBgEmphasisWordId(Object holder) {
        if (holder == null) return;
        BG_EMPHASIS_WORD_IDS.remove(holder);
    }

    private static boolean hasLitStop(int[] colors) {
        for (int color : colors) {
            if ((color >>> 24) >= LIT_ALPHA_THRESHOLD) return true;
        }
        return false;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
