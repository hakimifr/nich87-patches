package app.voidhack.extension.applemusic.playback;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Replaces the {@code MediaCodecInfo.isSeamlessAdaptationSupported(Format, Format, boolean)}
 * call inside {@code MediaCodecAudioRenderer.canKeepCodec} so matching Dolby Atmos
 * {@code audio/eac3-joc} track transitions keep the existing MediaCodec (result 3) instead of
 * forcing EOS drain plus flush or full codec reinitialization.
 */
public final class AtmosGapless {
    private static final String TAG = "VoidHackAtmosGapless";

    private static volatile FormatAccess formatAccess;
    private static volatile SeamlessAccess seamlessAccess;

    private AtmosGapless() {}

    public static boolean isSeamlessAdaptationSupported(
            Object mediaCodecInfo, Object format, Object nextFormat, boolean forAdaptation) {
        if (mediaCodecInfo == null || format == null || nextFormat == null) return false;
        try {
            FormatAccess access = getFormatAccess(format, nextFormat);
            if (access != null && canKeepAtmosCodec(format, nextFormat, access)) {
                return true;
            }
            Method method = getSeamlessMethod(mediaCodecInfo.getClass(), format, nextFormat);
            if (method == null) return false;
            return Boolean.TRUE.equals(method.invoke(mediaCodecInfo, format, nextFormat, forAdaptation));
        } catch (Throwable error) {
            Log.w(TAG, "MediaCodecInfo seamless adaptation check failed", error);
            return false;
        }
    }

    private static boolean canKeepAtmosCodec(
            Object format, Object nextFormat, FormatAccess access) throws ReflectiveOperationException {
        String mime = (String) access.sampleMimeType.get(format);
        if (!AtmosGaplessPolicy.MIME_E_AC3_JOC.equals(mime)) return false;
        String nextMime = (String) access.sampleMimeType.get(nextFormat);
        int channelCount = access.channelCount.getInt(format);
        int nextChannelCount = access.channelCount.getInt(nextFormat);
        int sampleRate = access.sampleRate.getInt(format);
        int nextSampleRate = access.sampleRate.getInt(nextFormat);
        int pcmEncoding = access.pcmEncoding.getInt(format);
        int nextPcmEncoding = access.pcmEncoding.getInt(nextFormat);
        boolean sameInitializationData = Boolean.TRUE.equals(
                access.initializationDataEquals.invoke(format, nextFormat));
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
    }

    private static FormatAccess getFormatAccess(Object format, Object nextFormat) {
        Class<?> formatClass = format.getClass();
        FormatAccess cached = formatAccess;
        if (cached != null && cached.formatClass == formatClass) return cached;
        try {
            Field sampleMimeType = formatClass.getField("sampleMimeType");
            Field channelCount = formatClass.getField("channelCount");
            Field sampleRate = formatClass.getField("sampleRate");
            Field pcmEncoding = formatClass.getField("pcmEncoding");
            Method initializationDataEquals = null;
            for (Method candidate : formatClass.getMethods()) {
                if ("initializationDataEquals".equals(candidate.getName())
                        && candidate.getParameterCount() == 1
                        && candidate.getParameterTypes()[0].isInstance(nextFormat)) {
                    initializationDataEquals = candidate;
                    break;
                }
            }
            if (!String.class.equals(sampleMimeType.getType())
                    || initializationDataEquals == null
                    || !boolean.class.equals(initializationDataEquals.getReturnType())) {
                return null;
            }
            FormatAccess access = new FormatAccess(
                    formatClass,
                    sampleMimeType,
                    channelCount,
                    sampleRate,
                    pcmEncoding,
                    initializationDataEquals);
            formatAccess = access;
            return access;
        } catch (Throwable error) {
            Log.w(TAG, "Format reflection unavailable", error);
            return null;
        }
    }

    private static Method getSeamlessMethod(Class<?> codecInfoClass, Object format, Object nextFormat) {
        SeamlessAccess cached = seamlessAccess;
        if (cached != null && cached.codecInfoClass == codecInfoClass) return cached.method;
        try {
            Method method = null;
            for (Method candidate : codecInfoClass.getMethods()) {
                if ("isSeamlessAdaptationSupported".equals(candidate.getName())
                        && candidate.getParameterCount() == 3
                        && boolean.class.equals(candidate.getParameterTypes()[2])
                        && candidate.getParameterTypes()[0].isInstance(format)
                        && candidate.getParameterTypes()[1].isInstance(nextFormat)
                        && boolean.class.equals(candidate.getReturnType())) {
                    method = candidate;
                    break;
                }
            }
            if (method == null) return null;
            seamlessAccess = new SeamlessAccess(codecInfoClass, method);
            return method;
        } catch (Throwable error) {
            Log.w(TAG, "MediaCodecInfo reflection unavailable", error);
            return null;
        }
    }

    private static final class FormatAccess {
        final Class<?> formatClass;
        final Field sampleMimeType;
        final Field channelCount;
        final Field sampleRate;
        final Field pcmEncoding;
        final Method initializationDataEquals;

        FormatAccess(
                Class<?> formatClass,
                Field sampleMimeType,
                Field channelCount,
                Field sampleRate,
                Field pcmEncoding,
                Method initializationDataEquals) {
            this.formatClass = formatClass;
            this.sampleMimeType = sampleMimeType;
            this.channelCount = channelCount;
            this.sampleRate = sampleRate;
            this.pcmEncoding = pcmEncoding;
            this.initializationDataEquals = initializationDataEquals;
        }
    }

    private static final class SeamlessAccess {
        final Class<?> codecInfoClass;
        final Method method;

        SeamlessAccess(Class<?> codecInfoClass, Method method) {
            this.codecInfoClass = codecInfoClass;
            this.method = method;
        }
    }
}
