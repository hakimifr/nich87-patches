package app.voidhack.extension.applemusic.playback;

/**
 * Pure-JVM compatibility, MP4 edit-list ({@code elst}), and PCM boundary splice policy for gapless
 * Dolby Atmos ({@code audio/eac3-joc}) playback.
 */
public final class AtmosGaplessPolicy {
    public static final String MIME_E_AC3_JOC = "audio/eac3-joc";
    public static final String MIME_E_AC3 = "audio/eac3";

    /** Upper sanity bound (~341 ms at 48 kHz) on leading priming trim parsed from an edit list. */
    public static final int MAX_START_TRIM_FRAMES = 16384;

    /** Maximum tolerance (in microseconds) when matching an output PTS step against the input step. */
    public static final long BOUNDARY_DELTA_TOLERANCE_US = 150L;

    /**
     * Default Dolby C2 E-AC-3 decoder output PTS lag (2 frames + 385 MDCT samples at 48 kHz =
     * 72,020 us) used only as a fallback when a track boundary lands on an exact 32 ms multiple
     * before a prior boundary has calibrated the live decoder lag.
     */
    public static final long DEFAULT_EAC3_CODEC_LAG_US = 72_020L;

    /** Minimum measured codec lag indicating T2_buf0 still carries Track 1 audio ahead of the seam. */
    public static final long BUFFERED_CODEC_LAG_THRESHOLD_US = 40_000L;

    public static final class EditListGapless {
        public final int startTrimFrames;
        public final long playableFrames;

        public EditListGapless(int startTrimFrames, long playableFrames) {
            this.startTrimFrames = startTrimFrames;
            this.playableFrames = playableFrames;
        }
    }

    public static final class BoundarySplice {
        /** Frames to keep starting from T2_buf0 before the cut begins. */
        public final int skipBeforeCutFrames;
        /** Total overlap/priming frames to drop across the track seam. */
        public final int totalTrimFrames;
        /** Trailing overlap frames from Track 1 past streamOffsetUs. */
        public final int endTrimFrames;
        /** Leading priming frames from Track 2 elst. */
        public final int startTrimFrames;

        public BoundarySplice(
                int skipBeforeCutFrames,
                int totalTrimFrames,
                int endTrimFrames,
                int startTrimFrames) {
            this.skipBeforeCutFrames = skipBeforeCutFrames;
            this.totalTrimFrames = totalTrimFrames;
            this.endTrimFrames = endTrimFrames;
            this.startTrimFrames = startTrimFrames;
        }
    }

    private AtmosGaplessPolicy() {}

    public static boolean isDolbyEac3Mime(String mimeType) {
        return MIME_E_AC3_JOC.equals(mimeType) || MIME_E_AC3.equals(mimeType);
    }

    public static boolean isEditListAudioMime(String mimeType) {
        return isDolbyEac3Mime(mimeType)
                || "audio/mp4a-latm".equals(mimeType)
                || "audio/alac".equals(mimeType);
    }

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
        return isDolbyEac3Mime(mimeType)
                && mimeType.equals(nextMimeType)
                && channelCount == nextChannelCount
                && sampleRate == nextSampleRate
                && pcmEncoding == nextPcmEncoding
                && initializationDataEquals;
    }

    /**
     * Converts an MP4 {@code elst} edit list into leading priming frames and total playable frames
     * at {@code sampleRate}. Returns {@code playableFrames == -1} when the edit duration is unset
     * (common in fragmented MP4 init segments with {@code segment_duration == 0}).
     */
    public static EditListGapless extractEditListGapless(
            long[] editDurations,
            long[] editMediaTimes,
            long trackTimescale,
            long movieTimescale,
            int sampleRate) {
        if (editDurations == null
                || editMediaTimes == null
                || editDurations.length == 0
                || editMediaTimes.length != editDurations.length
                || trackTimescale <= 0
                || sampleRate <= 0) {
            return new EditListGapless(0, -1L);
        }
        int entry = -1;
        for (int i = 0; i < editMediaTimes.length; i++) {
            if (editMediaTimes[i] >= 0) {
                entry = i;
                break;
            }
        }
        if (entry < 0) {
            return new EditListGapless(0, -1L);
        }
        long mediaTime = editMediaTimes[entry];
        int startTrim = 0;
        if (mediaTime > 0) {
            long scaled = Math.round((mediaTime * (double) sampleRate) / (double) trackTimescale);
            if (scaled > 0 && scaled <= MAX_START_TRIM_FRAMES) {
                startTrim = (int) scaled;
            }
        }
        long playableFrames = -1L;
        long editDuration = editDurations[entry];
        if (editDuration > 0 && movieTimescale > 0) {
            long scaledDur = Math.round((editDuration * (double) sampleRate) / (double) movieTimescale);
            if (scaledDur > 0) {
                playableFrames = scaledDur;
            }
        }
        return new EditListGapless(startTrim, playableFrames);
    }

    /**
     * Detects whether the current output buffer is {@code T2_buf0} (the first output buffer whose
     * PTS comes from Track 2) by matching the exact input PTS discontinuity
     * {@code streamOffsetUs - lastInputPtsUs}, with a calibrated codec-lag fallback when a track
     * boundary lands on an exact frame multiple.
     */
    public static boolean isTrackBoundaryOutputBuffer(
            long prevOutputPtsUs,
            long outputPtsUs,
            long lastInputPtsUs,
            long streamOffsetUs,
            long frameDurationUs,
            long knownCodecLagUs) {
        if (frameDurationUs <= 0L) return false;
        long lagWindowMinPts = streamOffsetUs - 200_000L;
        long lagWindowMaxPts = streamOffsetUs + frameDurationUs;
        if (outputPtsUs < lagWindowMinPts || outputPtsUs > lagWindowMaxPts) {
            return false;
        }
        long expectedDeltaUs = streamOffsetUs - lastInputPtsUs;
        boolean hasDistinctStep = Math.abs(expectedDeltaUs - frameDurationUs) > BOUNDARY_DELTA_TOLERANCE_US;
        if (hasDistinctStep && prevOutputPtsUs != Long.MIN_VALUE) {
            long actualDeltaUs = outputPtsUs - prevOutputPtsUs;
            if (Math.abs(actualDeltaUs - expectedDeltaUs) <= BOUNDARY_DELTA_TOLERANCE_US) {
                return true;
            }
            long lag = knownCodecLagUs > 0L ? knownCodecLagUs : DEFAULT_EAC3_CODEC_LAG_US;
            return outputPtsUs >= streamOffsetUs - lag + frameDurationUs - BOUNDARY_DELTA_TOLERANCE_US;
        }
        long lag = knownCodecLagUs > 0L ? knownCodecLagUs : DEFAULT_EAC3_CODEC_LAG_US;
        return outputPtsUs >= streamOffsetUs - lag - BOUNDARY_DELTA_TOLERANCE_US;
    }

    /**
     * Computes the sample-aligned boundary splice starting at {@code T2_buf0}.
     *
     * <p>Consecutive Apple Music Dolby Atmos HLS tracks overlap by 2 E-AC-3 frames (3,072 samples)
     * across Track 1's trailing overshoot past {@code streamOffsetUs} and Track 2's {@code elst}
     * pre-roll. When the Dolby C2 decoder exhibits its normal ~72 ms pipeline lag, {@code T2_buf0}
     * still holds Track 1's clean audio ahead of the ramp-in dip, so keeping {@code T2_buf0} and
     * dropping {@code totalTrimFrames} joins Track 1 directly onto Track 2.
     */
    public static BoundarySplice computeBoundarySpliceAtTrackStart(
            long lastInputPtsUs,
            long streamOffsetUs,
            int bufferFrames,
            int sampleRate,
            int nextStartTrimFrames,
            long measuredLagUs) {
        if (bufferFrames <= 0 || sampleRate <= 0) {
            return new BoundarySplice(0, 0, 0, 0);
        }
        int startTrimFrames = Math.max(0, Math.min(MAX_START_TRIM_FRAMES, nextStartTrimFrames));
        long frameDurationUs = Math.round((bufferFrames * 1_000_000.0) / sampleRate);
        long overshootUs = (lastInputPtsUs + frameDurationUs) - streamOffsetUs;
        int endTrimFrames = 0;
        if (overshootUs > 0L && overshootUs <= frameDurationUs) {
            endTrimFrames = (int) Math.min(
                    bufferFrames, Math.round((overshootUs * (double) sampleRate) / 1_000_000.0));
        } else if (overshootUs > frameDurationUs
                && startTrimFrames > bufferFrames
                && startTrimFrames <= bufferFrames * 2) {
            // When Track 1's HLS period duration is shorter than its raw frame count (e.g. due to
            // Track 1's own elst offset), the continuous E-AC-3 bitstream overlap is still 2 frames.
            endTrimFrames = (bufferFrames * 2) - startTrimFrames;
        }
        int totalTrimFrames = endTrimFrames + startTrimFrames;
        if (totalTrimFrames <= 0) {
            return new BoundarySplice(0, 0, 0, 0);
        }
        int skipBeforeCutFrames = measuredLagUs >= BUFFERED_CODEC_LAG_THRESHOLD_US ? bufferFrames : 0;
        return new BoundarySplice(skipBeforeCutFrames, totalTrimFrames, endTrimFrames, startTrimFrames);
    }
}
