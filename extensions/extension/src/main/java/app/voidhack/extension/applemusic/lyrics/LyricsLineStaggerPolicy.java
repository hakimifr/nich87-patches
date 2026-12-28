package app.voidhack.extension.applemusic.lyrics;

/**
 * Pure-JVM timing and spring math for staggered synced-lyrics line transitions.
 */
public final class LyricsLineStaggerPolicy {
    static final int MAX_STAGGER_LINES = 8;

    public static final int MIN_STEP_MS = 25;
    public static final int MAX_STEP_MS = 150;
    public static final int DEFAULT_STEP_MS = 75;
    public static final int STEP_INCREMENT_MS = 5;

    public static final int MIN_SCROLL_SPEED_PERCENT = 40;
    public static final int MAX_SCROLL_SPEED_PERCENT = 125;
    public static final int DEFAULT_SCROLL_SPEED_PERCENT = 70;
    public static final int SCROLL_SPEED_INCREMENT_PERCENT = 5;

    public static final int MIN_BOUNCE_PERCENT = 0;
    public static final int MAX_BOUNCE_PERCENT = 100;
    public static final int DEFAULT_BOUNCE_PERCENT = 35;
    public static final int BOUNCE_INCREMENT_PERCENT = 5;

    private static final double STEP_DECAY = 0.90;
    private static final float REFERENCE_DURATION_MS = 750.0f;
    private static final float MIN_TEMPO_SCALE = 0.60f;
    private static final double OMEGA_N = 6.8;

    private LyricsLineStaggerPolicy() {}

    public static int clampStepMs(int stepMs) {
        return Math.max(MIN_STEP_MS, Math.min(MAX_STEP_MS, stepMs));
    }

    public static int clampScrollSpeedPercent(int percent) {
        return Math.max(MIN_SCROLL_SPEED_PERCENT, Math.min(MAX_SCROLL_SPEED_PERCENT, percent));
    }

    public static int clampBouncePercent(int percent) {
        return Math.max(MIN_BOUNCE_PERCENT, Math.min(MAX_BOUNCE_PERCENT, percent));
    }

    public static long scaledDurationMs(long baseDurationMs, int scrollSpeedPercent) {
        long base = baseDurationMs > 0L ? baseDurationMs : (long) REFERENCE_DURATION_MS;
        int speed = clampScrollSpeedPercent(scrollSpeedPercent);
        return Math.round(base * (100.0 / speed));
    }

    public static long staggerDelayMs(int holderPos, int anchorPos, long moveDurationMs, int deltaY) {
        return staggerDelayMs(holderPos, anchorPos, moveDurationMs, deltaY, DEFAULT_STEP_MS);
    }

    /**
     * Computes the per-line start delay (ms) for a RecyclerView move animation.
     *
     * <p>During normal forward playback ({@code deltaY < 0}), departing lines above and the newly
     * active line at {@code anchorPos} start immediately ({@code 0 ms}), while upcoming lines below
     * cascade in with a gently tapering wave across up to {@value #MAX_STAGGER_LINES} lines.
     * During backward seeks ({@code deltaY > 0}), lines radiate outward from {@code anchorPos}.
     */
    public static long staggerDelayMs(
            int holderPos,
            int anchorPos,
            long moveDurationMs,
            int deltaY,
            int stepMs) {
        if (anchorPos < 0 || holderPos < 0 || deltaY == 0) {
            return 0L;
        }
        int distance;
        if (deltaY < 0) {
            if (holderPos <= anchorPos) return 0L;
            distance = holderPos - anchorPos;
        } else {
            if (holderPos == anchorPos) return 0L;
            distance = Math.abs(holderPos - anchorPos);
        }
        int clamped = Math.min(distance, MAX_STAGGER_LINES);
        double sum = 0.0;
        double step = clampStepMs(stepMs);
        for (int i = 0; i < clamped; i++) {
            sum += step;
            step *= STEP_DECAY;
        }
        float duration = moveDurationMs > 0L ? (float) moveDurationMs : REFERENCE_DURATION_MS;
        float tempoScale = Math.max(MIN_TEMPO_SCALE, Math.min(1.0f, duration / REFERENCE_DURATION_MS));
        return Math.round(sum * tempoScale);
    }

    /**
     * Returns whether this moving row should use the spring interpolator.
     */
    public static boolean shouldBounce(int holderPos, int anchorPos, int deltaY) {
        if (anchorPos < 0 || holderPos < 0 || deltaY == 0) {
            return false;
        }
        return deltaY > 0 || holderPos >= anchorPos;
    }

    public static float springProgress(float t) {
        return springProgress(t, DEFAULT_BOUNCE_PERCENT);
    }

    /**
     * Evaluates the normalized spring curve at progress {@code t} in {@code [0, 1]} for the given
     * {@code bouncePercent} ({@code 0} = critically damped with no overshoot, {@code 100} = strongest bounce).
     */
    public static float springProgress(float t, int bouncePercent) {
        if (t <= 0.0f) return 0.0f;
        if (t >= 1.0f) return 1.0f;
        int clamped = clampBouncePercent(bouncePercent);
        if (clamped == 0) {
            double raw = rawCritical(t);
            double norm = rawCritical(1.0);
            return (float) (raw / norm);
        }
        double zeta = 0.84 - 0.32 * (clamped / 100.0);
        double raw = rawUnderdamped(t, zeta);
        double norm = rawUnderdamped(1.0, zeta);
        return (float) (raw / norm);
    }

    private static double rawCritical(double t) {
        return 1.0 - (1.0 + OMEGA_N * t) * Math.exp(-OMEGA_N * t);
    }

    private static double rawUnderdamped(double t, double zeta) {
        double sqrtTerm = Math.sqrt(1.0 - zeta * zeta);
        double omegaD = OMEGA_N * sqrtTerm;
        double dampRatio = zeta / sqrtTerm;
        double decay = Math.exp(-zeta * OMEGA_N * t);
        double angle = omegaD * t;
        return 1.0 - decay * (Math.cos(angle) + dampRatio * Math.sin(angle));
    }
}
