package app.voidhack.extension.applemusic.playback;

/**
 * Pure-JVM compatibility predicate for keeping one Dolby Atmos MediaCodec alive across
 * consecutive E-AC-3 JOC tracks instead of draining, flushing, or recreating it.
 */
public final class AtmosGaplessPolicy {
    public static final String MIME_E_AC3_JOC = "audio/eac3-joc";

    private AtmosGaplessPolicy() {}

    public static boolean canKeepAtmosCodec(
            String mimeType,
            int channelCount,
            int sampleRate,
            int pcmEncoding,
            String nextMimeType,
            int nextChannelCount,
            int nextSampleRate,
            int nextPcmEncoding,
            boolean initializationDataEquals) {
        return MIME_E_AC3_JOC.equals(mimeType)
                && MIME_E_AC3_JOC.equals(nextMimeType)
                && channelCount == nextChannelCount
                && sampleRate == nextSampleRate
                && pcmEncoding == nextPcmEncoding
                && initializationDataEquals;
    }
}
