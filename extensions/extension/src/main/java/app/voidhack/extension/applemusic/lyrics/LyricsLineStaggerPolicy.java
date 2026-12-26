package app.voidhack.extension.applemusic.lyrics;

/**
 * Pure-JVM timing and spring math for staggered synced-lyrics line transitions.
 */
public final class LyricsLineStaggerPolicy {
    static final int MAX_STAGGER_LINES = 8;
    private static final double BASE_STEP_MS = 55.0;
    private static final double STEP_DECAY = 0.90;
    private static final float REFERENCE_DURATION_MS = 750.0f;
    private static final float MIN_TEMPO_SCALE = 0.60f;

    // Underdamped harmonic oscillator (zeta = 0.72, omega_n = 7.5): ~4% single overshoot, no wobble.
    private static final double ZETA = 0.72;
    private static final double OMEGA_N = 7.5;
    private static final double SQRT_TERM = Math.sqrt(1.0 - ZETA * ZETA);
    private static final double OMEGA_D = OMEGA_N * SQRT_TERM;
    private static final double DAMP_RATIO = ZETA / SQRT_TERM;
    private static final double SPRING_NORM = rawSpring(1.0);

    private LyricsLineStaggerPolicy() {}

    /**
     * Computes the per-line start delay (ms) for a RecyclerView move animation.
     *
     * <p>During normal forward playback ({@code deltaY < 0}), departing lines above and the newly
     * active line at {@code anchorPos} start immediately ({@code 0 ms}), while upcoming lines below
     * cascade in with a gently tapering wave across up to {@value #MAX_STAGGER_LINES} lines.
     * During backward seeks ({@code deltaY > 0}), lines radiate outward from {@code anchorPos}.
     */
    public static long staggerDelayMs(int holderPos, int anchorPos, long moveDurationMs, int deltaY) {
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
        double step = BASE_STEP_MS;
        for (int i = 0; i < clamped; i++) {
            sum += step;
            step *= STEP_DECAY;
        }
        float duration = moveDurationMs > 0L ? (float) moveDurationMs : REFERENCE_DURATION_MS;
        float tempoScale = Math.max(MIN_TEMPO_SCALE, Math.min(1.0f, duration / REFERENCE_DURATION_MS));
        return Math.round(sum * tempoScale);
    }

    /**
     * Returns whether this moving row should use the subtle spring bounce interpolator.
     */
    public static boolean shouldBounce(int holderPos, int anchorPos, int deltaY) {
        if (anchorPos < 0 || holderPos < 0 || deltaY == 0) {
            return false;
        }
        return deltaY > 0 || holderPos >= anchorPos;
    }

    /**
     * Evaluates the normalized underdamped spring curve at progress {@code t} in {@code [0, 1]}.
     */
    public static float springProgress(float t) {
        if (t <= 0.0f) return 0.0f;
        if (t >= 1.0f) return 1.0f;
        return (float) (rawSpring(t) / SPRING_NORM);
    }

    private static double rawSpring(double t) {
        double decay = Math.exp(-ZETA * OMEGA_N * t);
        double angle = OMEGA_D * t;
        return 1.0 - decay * (Math.cos(angle) + DAMP_RATIO * Math.sin(angle));
    }
}
