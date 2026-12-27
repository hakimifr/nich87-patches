package app.voidhack.extension.applemusic.playback;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Runtime hooks for gapless Dolby Atmos ({@code audio/eac3-joc}) playback:
 * <ol>
 *   <li>Reads {@code elst} edit-list priming in {@code FragmentedMp4Extractor.modifyTrack}.</li>
 *   <li>Keeps the Dolby {@code MediaCodec} alive (result 3) across matching E-AC-3 JOC tracks in
 *       {@code MediaCodecAudioRenderer.canKeepCodec}, even when {@code encoderDelay} is populated.</li>
 *   <li>Detects the exact output buffer at each track boundary via the input/output PTS step and
 *       splices out Track N's trailing overlap plus Track N+1's {@code elst} pre-roll directly on
 *       decoded 16-bit PCM without flushing the codec or {@code AudioTrack}.</li>
 * </ol>
 */
public final class AtmosGapless {
    private static final String TAG = "VoidHackAtmosGapless";
    private static final int ENCODING_PCM_16BIT = 2;
    private static final long TIME_UNSET = Long.MIN_VALUE + 1L;

    private static volatile FormatAccess formatAccess;
    private static volatile TrackAccess trackAccess;
    private static volatile RendererAccess rendererAccess;

    private static final Map<Object, AtmosGaplessPolicy.EditListGapless> FORMAT_EDIT_INFO =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, RendererState> RENDERER_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());

    private AtmosGapless() {}

    /**
     * Hooked from {@code FragmentedMp4Extractor.modifyTrack(Track)}. Extracts {@code elst}
     * priming for E-AC-3 / E-AC-3 JOC tracks and propagates it into {@code Format.encoderDelay}
     * so it survives downstream {@code Format} copies.
     */
    public static Object modifyFragmentedTrack(Object track) {
        if (track == null) return null;
        try {
            TrackAccess ta = getTrackAccess(track);
            if (ta == null) return track;
            Object format = ta.format.get(track);
            if (format == null) return track;
            FormatAccess fa = getFormatAccess(format);
            if (fa == null) return track;
            String mime = (String) fa.sampleMimeType.get(format);
            if (!AtmosGaplessPolicy.isDolbyEac3Mime(mime)) return track;

            int sampleRate = fa.sampleRate.getInt(format);
            long timescale = ta.timescale.getLong(track);
            long movieTimescale = ta.movieTimescale.getLong(track);
            long[] editDurations = (long[]) ta.editListDurations.get(track);
            long[] editMediaTimes = (long[]) ta.editListMediaTimes.get(track);

            AtmosGaplessPolicy.EditListGapless gapless = AtmosGaplessPolicy.extractEditListGapless(
                    editDurations, editMediaTimes, timescale, movieTimescale, sampleRate);

            Object targetFormat = format;
            Object targetTrack = track;
            if (gapless.startTrimFrames > 0 && fa.copyWithGaplessInfo != null && ta.copyWithFormat != null) {
                int existingPadding = fa.encoderPadding.getInt(format);
                Object copiedFormat = fa.copyWithGaplessInfo.invoke(format, gapless.startTrimFrames, existingPadding);
                if (copiedFormat != null) {
                    Object copiedTrack = ta.copyWithFormat.invoke(track, copiedFormat);
                    if (copiedTrack != null) {
                        targetFormat = copiedFormat;
                        targetTrack = copiedTrack;
                    }
                }
            }
            FORMAT_EDIT_INFO.put(targetFormat, gapless);
            return targetTrack;
        } catch (Throwable error) {
            Log.w(TAG, "modifyFragmentedTrack failed", error);
            return track;
        }
    }

    /**
     * Hooked from {@code MediaCodecAudioRenderer.canKeepCodec} right after the
     * {@code codecMaxInputSize} check so matching E-AC-3 JOC tracks return result 3 (keep without
     * flush/reconfigure) even when {@code encoderDelay} / {@code encoderPadding} are non-zero.
     */
    public static boolean canKeepAtmosCodec(Object format, Object nextFormat) {
        if (format == null || nextFormat == null) return false;
        try {
            FormatAccess fa = getFormatAccess(format);
            if (fa == null) return false;
            String mime = (String) fa.sampleMimeType.get(format);
            if (!AtmosGaplessPolicy.isDolbyEac3Mime(mime)) return false;
            String nextMime = (String) fa.sampleMimeType.get(nextFormat);
            int channelCount = fa.channelCount.getInt(format);
            int nextChannelCount = fa.channelCount.getInt(nextFormat);
            int sampleRate = fa.sampleRate.getInt(format);
            int nextSampleRate = fa.sampleRate.getInt(nextFormat);
            int pcmEncoding = fa.pcmEncoding.getInt(format);
            int nextPcmEncoding = fa.pcmEncoding.getInt(nextFormat);
            boolean sameInitializationData = Boolean.TRUE.equals(
                    fa.initializationDataEquals.invoke(format, nextFormat));
            return AtmosGaplessPolicy.canKeepAtmosCodec(
                    mime,
                    channelCount,
                    sampleRate,
                    pcmEncoding,
                    nextMime,
                    nextChannelCount,
                    nextSampleRate,
                    nextPcmEncoding,
                    sameInitializationData);
        } catch (Throwable error) {
            Log.w(TAG, "canKeepAtmosCodec failed", error);
            return false;
        }
    }

    /**
     * Hooked from {@code MediaCodecAudioRenderer.onOutputFormatChanged} right before
     * {@code audioSink.configure(...)}. Records the decoded PCM layout and returns {@code true}
     * for Atmos/E-AC-3 PCM streams so the caller zeroes the sink's trim counts.
     */
    public static boolean onOutputFormatChanged(
            Object renderer, int pcmEncoding, int channelCount, int sampleRate, Object inputFormat) {
        if (renderer == null) return false;
        try {
            RendererState state = getOrCreateState(renderer);
            state.resetTransient();
            state.pcmEncoding = pcmEncoding;
            state.outputChannels = channelCount;
            state.outputSampleRate = sampleRate;
            state.bytesPerFrame = pcmEncoding == ENCODING_PCM_16BIT && channelCount > 0
                    ? channelCount * 2
                    : 0;
            return isDolbyFormat(inputFormat) && state.bytesPerFrame > 0;
        } catch (Throwable error) {
            Log.w(TAG, "onOutputFormatChanged hook failed", error);
            return false;
        }
    }

    /** Hooked at the start of {@code MediaCodecAudioRenderer.onStreamChanged(Format[], long)}. */
    public static void onStreamChanged(Object renderer, Object[] formats, long streamOffsetUs) {
        if (renderer == null) return;
        try {
            RendererAccess ra = getRendererAccess(renderer);
            long lastInputTimeUs = ra != null ? ra.lastInputTimeUs.getLong(renderer) : TIME_UNSET;
            if (lastInputTimeUs == TIME_UNSET) return;
            RendererState state = getOrCreateState(renderer);
            Object nextFormat = (formats != null && formats.length > 0) ? formats[0] : null;
            int nextStartTrim = 0;
            if (nextFormat != null && isDolbyFormat(nextFormat)) {
                nextStartTrim = resolveEditListInfo(nextFormat).startTrimFrames;
            }
            state.pendingBoundaries.addLast(
                    new StreamBoundary(lastInputTimeUs, streamOffsetUs, nextStartTrim));
        } catch (Throwable error) {
            Log.w(TAG, "onStreamChanged hook failed", error);
        }
    }

    /** Hooked at the start of {@code MediaCodecAudioRenderer.onPositionReset}. */
    public static void onPositionReset(Object renderer) {
        if (renderer == null) return;
        RendererState state = RENDERER_STATES.get(renderer);
        if (state != null) {
            state.resetTransient();
        }
    }

    /** Hooked at the start of {@code MediaCodecAudioRenderer.onDisabled}. */
    public static void onDisabled(Object renderer) {
        if (renderer == null) return;
        RendererState state = RENDERER_STATES.get(renderer);
        if (state != null) {
            state.resetAll();
        }
    }

    /** Stashes per-call metadata before {@link #trimOutputBuffer} runs on the same playback thread. */
    public static void prepareOutputBuffer(Object renderer, boolean isLastOutputBuffer, Object outputFormat) {
        if (renderer == null) return;
        RendererState state = RENDERER_STATES.get(renderer);
        if (state == null) return;
        state.callOutputFormat = outputFormat;
    }

    /**
     * Hooked in {@code MediaCodecAudioRenderer.processOutputBuffer} right before
     * {@code audioSink.handleBuffer(byteBuffer, ptsUs)}.
     *
     * @return {@code true} if the entire PCM buffer was trimmed away and the caller should skip
     *     {@code audioSink.handleBuffer} and release the output buffer directly.
     */
    public static boolean trimOutputBuffer(
            Object renderer, ByteBuffer byteBuffer, int outputIndex, long ptsUs) {
        if (renderer == null || byteBuffer == null) return false;
        try {
            RendererState state = RENDERER_STATES.get(renderer);
            if (state == null || state.bytesPerFrame <= 0) return false;

            Object outputFormat = state.callOutputFormat;
            if (!isDolbyFormat(outputFormat)) return false;

            // Never double-trim when MediaCodecAudioRenderer retries the same buffer after
            // AudioSink.handleBuffer() returned false (AudioTrack buffer temporarily full).
            if (state.lastProcessedIndex == outputIndex && state.lastProcessedPtsUs == ptsUs) {
                return !byteBuffer.hasRemaining();
            }
            long prevPtsUs = state.lastProcessedPtsUs;
            state.lastProcessedIndex = outputIndex;
            state.lastProcessedPtsUs = ptsUs;

            int bytesPerFrame = state.bytesPerFrame;
            int totalFrames = byteBuffer.remaining() / bytesPerFrame;
            if (totalFrames <= 0) return false;

            long frameDurationUs = state.outputSampleRate > 0
                    ? Math.round((totalFrames * 1_000_000.0) / state.outputSampleRate)
                    : 32_000L;

            StreamBoundary boundary = state.pendingBoundaries.peekFirst();
            if (boundary != null && AtmosGaplessPolicy.isTrackBoundaryOutputBuffer(
                    prevPtsUs,
                    ptsUs,
                    boundary.lastInputTimeUs,
                    boundary.streamOffsetUs,
                    frameDurationUs,
                    state.knownCodecLagUs)) {
                state.pendingBoundaries.pollFirst();
                long measuredLagUs = boundary.streamOffsetUs - ptsUs;
                if (measuredLagUs >= 0L && measuredLagUs <= 200_000L) {
                    state.knownCodecLagUs = measuredLagUs;
                }
                AtmosGaplessPolicy.BoundarySplice splice =
                        AtmosGaplessPolicy.computeBoundarySpliceAtTrackStart(
                                boundary.lastInputTimeUs,
                                boundary.streamOffsetUs,
                                totalFrames,
                                state.outputSampleRate,
                                boundary.nextStartTrimFrames,
                                measuredLagUs);
                state.spliceSkipBeforeCutFrames = splice.skipBeforeCutFrames;
                state.spliceTrimRemainingFrames = splice.totalTrimFrames;
                Log.d(TAG, "splice ptsUs=" + ptsUs
                        + " lagUs=" + measuredLagUs
                        + " endTrim=" + splice.endTrimFrames
                        + " startTrim=" + splice.startTrimFrames
                        + " skip=" + splice.skipBeforeCutFrames
                        + " trim=" + splice.totalTrimFrames);
            }

            if (state.spliceTrimRemainingFrames <= 0) {
                return false;
            }

            int pos = byteBuffer.position();
            if (state.spliceSkipBeforeCutFrames >= totalFrames) {
                state.spliceSkipBeforeCutFrames -= totalFrames;
                return false;
            }

            if (state.spliceSkipBeforeCutFrames > 0) {
                int keepHead = state.spliceSkipBeforeCutFrames;
                int availableTail = totalFrames - keepHead;
                int trimNow = Math.min(availableTail, state.spliceTrimRemainingFrames);
                if (trimNow == availableTail) {
                    byteBuffer.limit(pos + keepHead * bytesPerFrame);
                    state.spliceSkipBeforeCutFrames = 0;
                    state.spliceTrimRemainingFrames -= trimNow;
                    return false;
                }
                state.spliceSkipBeforeCutFrames = 0;
                return false;
            }

            int trimNow = Math.min(totalFrames, state.spliceTrimRemainingFrames);
            state.spliceTrimRemainingFrames -= trimNow;
            if (trimNow >= totalFrames) {
                byteBuffer.position(byteBuffer.limit());
                return true;
            }
            byteBuffer.position(pos + trimNow * bytesPerFrame);
            return false;
        } catch (Throwable error) {
            Log.w(TAG, "trimOutputBuffer failed", error);
            return false;
        }
    }

    private static AtmosGaplessPolicy.EditListGapless resolveEditListInfo(Object format)
            throws ReflectiveOperationException {
        AtmosGaplessPolicy.EditListGapless cached = FORMAT_EDIT_INFO.get(format);
        if (cached != null) return cached;
        FormatAccess fa = getFormatAccess(format);
        int delay = fa != null ? Math.max(0, fa.encoderDelay.getInt(format)) : 0;
        return new AtmosGaplessPolicy.EditListGapless(delay, -1L);
    }

    private static boolean isDolbyFormat(Object format) throws ReflectiveOperationException {
        if (format == null) return false;
        FormatAccess fa = getFormatAccess(format);
        if (fa == null) return false;
        String mime = (String) fa.sampleMimeType.get(format);
        return AtmosGaplessPolicy.isDolbyEac3Mime(mime);
    }

    private static RendererState getOrCreateState(Object renderer) {
        synchronized (RENDERER_STATES) {
            RendererState state = RENDERER_STATES.get(renderer);
            if (state == null) {
                state = new RendererState();
                RENDERER_STATES.put(renderer, state);
            }
            return state;
        }
    }

    private static FormatAccess getFormatAccess(Object format) {
        Class<?> formatClass = format.getClass();
        FormatAccess cached = formatAccess;
        if (cached != null && cached.formatClass == formatClass) return cached;
        try {
            Field sampleMimeType = formatClass.getField("sampleMimeType");
            Field channelCount = formatClass.getField("channelCount");
            Field sampleRate = formatClass.getField("sampleRate");
            Field pcmEncoding = formatClass.getField("pcmEncoding");
            Field encoderDelay = formatClass.getField("encoderDelay");
            Field encoderPadding = formatClass.getField("encoderPadding");
            Method initializationDataEquals = null;
            Method copyWithGaplessInfo = null;
            for (Method candidate : formatClass.getMethods()) {
                String name = candidate.getName();
                if ("initializationDataEquals".equals(name)
                        && candidate.getParameterCount() == 1
                        && candidate.getParameterTypes()[0] == formatClass
                        && boolean.class.equals(candidate.getReturnType())) {
                    initializationDataEquals = candidate;
                } else if ("copyWithGaplessInfo".equals(name)
                        && candidate.getParameterCount() == 2
                        && int.class.equals(candidate.getParameterTypes()[0])
                        && int.class.equals(candidate.getParameterTypes()[1])
                        && formatClass.equals(candidate.getReturnType())) {
                    copyWithGaplessInfo = candidate;
                }
            }
            if (!String.class.equals(sampleMimeType.getType()) || initializationDataEquals == null) {
                return null;
            }
            FormatAccess access = new FormatAccess(
                    formatClass,
                    sampleMimeType,
                    channelCount,
                    sampleRate,
                    pcmEncoding,
                    encoderDelay,
                    encoderPadding,
                    initializationDataEquals,
                    copyWithGaplessInfo);
            formatAccess = access;
            return access;
        } catch (Throwable error) {
            Log.w(TAG, "Format reflection unavailable", error);
            return null;
        }
    }

    private static TrackAccess getTrackAccess(Object track) {
        Class<?> trackClass = track.getClass();
        TrackAccess cached = trackAccess;
        if (cached != null && cached.trackClass == trackClass) return cached;
        try {
            Field format = trackClass.getField("format");
            Field timescale = trackClass.getField("timescale");
            Field movieTimescale = trackClass.getField("movieTimescale");
            Field editListDurations = trackClass.getField("editListDurations");
            Field editListMediaTimes = trackClass.getField("editListMediaTimes");
            Method copyWithFormat = null;
            for (Method candidate : trackClass.getMethods()) {
                if ("copyWithFormat".equals(candidate.getName())
                        && candidate.getParameterCount() == 1
                        && trackClass.equals(candidate.getReturnType())) {
                    copyWithFormat = candidate;
                    break;
                }
            }
            TrackAccess access = new TrackAccess(
                    trackClass,
                    format,
                    timescale,
                    movieTimescale,
                    editListDurations,
                    editListMediaTimes,
                    copyWithFormat);
            trackAccess = access;
            return access;
        } catch (Throwable error) {
            Log.w(TAG, "Track reflection unavailable", error);
            return null;
        }
    }

    private static RendererAccess getRendererAccess(Object renderer) {
        Class<?> cls = renderer.getClass();
        RendererAccess cached = rendererAccess;
        if (cached != null && cached.rendererClass == cls) return cached;
        try {
            Field lastInputTimeUs = findDeclaredField(cls, "lastInputTimeUs");
            if (lastInputTimeUs == null) return null;
            lastInputTimeUs.setAccessible(true);
            RendererAccess access = new RendererAccess(cls, lastInputTimeUs);
            rendererAccess = access;
            return access;
        } catch (Throwable error) {
            Log.w(TAG, "Renderer reflection unavailable", error);
            return null;
        }
    }

    private static Field findDeclaredField(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static final class StreamBoundary {
        final long lastInputTimeUs;
        final long streamOffsetUs;
        final int nextStartTrimFrames;

        StreamBoundary(long lastInputTimeUs, long streamOffsetUs, int nextStartTrimFrames) {
            this.lastInputTimeUs = lastInputTimeUs;
            this.streamOffsetUs = streamOffsetUs;
            this.nextStartTrimFrames = nextStartTrimFrames;
        }
    }

    private static final class RendererState {
        int pcmEncoding;
        int outputChannels;
        int outputSampleRate;
        int bytesPerFrame;

        long knownCodecLagUs;

        final ArrayDeque<StreamBoundary> pendingBoundaries = new ArrayDeque<>();

        int spliceSkipBeforeCutFrames;
        int spliceTrimRemainingFrames;

        int lastProcessedIndex = -1;
        long lastProcessedPtsUs = Long.MIN_VALUE;

        Object callOutputFormat;

        void resetTransient() {
            pendingBoundaries.clear();
            spliceSkipBeforeCutFrames = 0;
            spliceTrimRemainingFrames = 0;
            lastProcessedIndex = -1;
            lastProcessedPtsUs = Long.MIN_VALUE;
            callOutputFormat = null;
        }

        void resetAll() {
            resetTransient();
            knownCodecLagUs = 0L;
            pcmEncoding = 0;
            outputChannels = 0;
            outputSampleRate = 0;
            bytesPerFrame = 0;
        }
    }

    private static final class FormatAccess {
        final Class<?> formatClass;
        final Field sampleMimeType;
        final Field channelCount;
        final Field sampleRate;
        final Field pcmEncoding;
        final Field encoderDelay;
        final Field encoderPadding;
        final Method initializationDataEquals;
        final Method copyWithGaplessInfo;

        FormatAccess(
                Class<?> formatClass,
                Field sampleMimeType,
                Field channelCount,
                Field sampleRate,
                Field pcmEncoding,
                Field encoderDelay,
                Field encoderPadding,
                Method initializationDataEquals,
                Method copyWithGaplessInfo) {
            this.formatClass = formatClass;
            this.sampleMimeType = sampleMimeType;
            this.channelCount = channelCount;
            this.sampleRate = sampleRate;
            this.pcmEncoding = pcmEncoding;
            this.encoderDelay = encoderDelay;
            this.encoderPadding = encoderPadding;
            this.initializationDataEquals = initializationDataEquals;
            this.copyWithGaplessInfo = copyWithGaplessInfo;
        }
    }

    private static final class TrackAccess {
        final Class<?> trackClass;
        final Field format;
        final Field timescale;
        final Field movieTimescale;
        final Field editListDurations;
        final Field editListMediaTimes;
        final Method copyWithFormat;

        TrackAccess(
                Class<?> trackClass,
                Field format,
                Field timescale,
                Field movieTimescale,
                Field editListDurations,
                Field editListMediaTimes,
                Method copyWithFormat) {
            this.trackClass = trackClass;
            this.format = format;
            this.timescale = timescale;
            this.movieTimescale = movieTimescale;
            this.editListDurations = editListDurations;
            this.editListMediaTimes = editListMediaTimes;
            this.copyWithFormat = copyWithFormat;
        }
    }

    private static final class RendererAccess {
        final Class<?> rendererClass;
        final Field lastInputTimeUs;

        RendererAccess(Class<?> rendererClass, Field lastInputTimeUs) {
            this.rendererClass = rendererClass;
            this.lastInputTimeUs = lastInputTimeUs;
        }
    }
}
