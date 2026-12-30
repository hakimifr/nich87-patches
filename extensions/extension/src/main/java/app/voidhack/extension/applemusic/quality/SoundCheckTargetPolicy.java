package app.voidhack.extension.applemusic.quality;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure-Java loudness and PCM scaling policy for stereo and binaural AAC/ALAC playback.
 * Dolby bitstreams are deliberately left unchanged.
 */
public final class SoundCheckTargetPolicy {
    public static final float DEFAULT_TARGET_LUFS = -16.0f;
    public static final float ASSUMED_BINAURAL_SOURCE_LUFS = -18.0f;
    public static final float MAX_GAIN = 2.5118864f; // +8 dB, corresponding to -18 -> -10 LUFS
    public static final float[] TARGET_OPTIONS = {-18.0f, -16.0f, -14.0f, -12.0f, -10.0f};

    private static final String MIME_AAC = "audio/mp4a-latm";
    private static final String MIME_ALAC = "audio/alac";

    private SoundCheckTargetPolicy() {}

    public static boolean isBinauralGroup(String audioGroupId) {
        return audioGroupId != null && audioGroupId.toLowerCase(java.util.Locale.ROOT).contains("binaural");
    }

    public static boolean isBinauralAac(String sampleMimeType, String audioGroupId) {
        return MIME_AAC.equals(sampleMimeType) && isBinauralGroup(audioGroupId);
    }

    public static boolean isTargetFormat(String sampleMimeType, String codecs) {
        if (isDolbyMime(sampleMimeType, codecs)) return false;
        return MIME_AAC.equals(sampleMimeType) || MIME_ALAC.equals(sampleMimeType);
    }

    public static boolean isDolbyMime(String sampleMimeType, String codecs) {
        if (sampleMimeType != null && (sampleMimeType.startsWith("audio/eac3") || sampleMimeType.startsWith("audio/ac3")
                || sampleMimeType.startsWith("audio/ac4"))) return true;
        return "ec-3".equalsIgnoreCase(codecs) || "ec+3".equalsIgnoreCase(codecs)
                || "ac-3".equalsIgnoreCase(codecs) || "ac-4".equalsIgnoreCase(codecs);
    }

    /**
     * Returns the PCM gain applied before the AudioTrack sink. A gain of 1.0 means
     * stock Sound Check behavior stays untouched.
     */
    public static float gain(boolean soundCheckEnabled, String sampleMimeType, String codecs,
                             String audioGroupId, float loudness, float targetLufs) {
        if (!soundCheckEnabled || !isTargetFormat(sampleMimeType, codecs)) return 1.0f;
        float sourceLufs;
        if (Float.isNaN(loudness) || Float.isInfinite(loudness)) {
            if (!isBinauralGroup(audioGroupId)) return 1.0f;
            sourceLufs = ASSUMED_BINAURAL_SOURCE_LUFS;
        } else {
            sourceLufs = loudness;
        }
        double computed = Math.pow(10.0d, ((double) targetLufs - sourceLufs) / 20.0d);
        if (Double.isNaN(computed) || Double.isInfinite(computed) || computed <= 0.0d) return 1.0f;
        return (float) Math.min(MAX_GAIN, computed);
    }

    /**
     * Scales one PCM buffer in place without moving its position or limit.
     * Unsigned 8-bit PCM is intentionally unsupported.
     */
    public static boolean scalePcm(ByteBuffer buffer, int encoding, float gain) {
        if (buffer == null || !buffer.hasRemaining() || Math.abs(gain - 1.0f) < 0.00001f) return false;
        int normalized = AudioQualityModels.normalizePcmEncoding(encoding);
        if (normalized != AudioQualityModels.ENCODING_PCM_16BIT
                && normalized != AudioQualityModels.ENCODING_PCM_24BIT_PACKED
                && normalized != AudioQualityModels.ENCODING_PCM_32BIT
                && normalized != AudioQualityModels.ENCODING_PCM_FLOAT) return false;
        ByteBuffer view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        int p = buffer.position();
        int end = buffer.limit();
        int width = AudioQualityModels.bytesPerSample(normalized);
        boolean changed = false;
        while (p + width <= end) {
            if (normalized == AudioQualityModels.ENCODING_PCM_16BIT) {
                int value = view.getShort(p);
                int scaled = clampInteger(Math.rint(value * (double) gain), -32768, 32767);
                view.putShort(p, (short) scaled);
            } else if (normalized == AudioQualityModels.ENCODING_PCM_24BIT_PACKED) {
                int value = (view.get(p) & 0xFF)
                        | ((view.get(p + 1) & 0xFF) << 8)
                        | (view.get(p + 2) << 16);
                int scaled = clampInteger(Math.rint(value * (double) gain), -8388608, 8388607);
                view.put(p, (byte) (scaled & 0xFF));
                view.put(p + 1, (byte) ((scaled >>> 8) & 0xFF));
                view.put(p + 2, (byte) ((scaled >>> 16) & 0xFF));
            } else if (normalized == AudioQualityModels.ENCODING_PCM_32BIT) {
                int value = view.getInt(p);
                int scaled = clampLong(Math.rint(value * (double) gain),
                        Integer.MIN_VALUE, Integer.MAX_VALUE);
                view.putInt(p, scaled);
            } else if (normalized == AudioQualityModels.ENCODING_PCM_FLOAT) {
                float value = view.getFloat(p);
                float scaled = Float.isNaN(value) ? 0.0f : value * gain;
                if (scaled > 1.0f) scaled = 1.0f;
                else if (scaled < -1.0f) scaled = -1.0f;
                view.putFloat(p, scaled);
            } else {
                return false;
            }
            p += width;
            changed = true;
        }
        return changed;
    }

    private static int clampInteger(double value, int min, int max) {
        if (value <= min) return min;
        if (value >= max) return max;
        return (int) value;
    }

    private static int clampLong(double value, long min, long max) {
        if (value <= min) return (int) min;
        if (value >= max) return (int) max;
        return (int) value;
    }
}
