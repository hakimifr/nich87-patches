package app.voidhack.extension.applemusic.quality;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Applies Sound Check target gain to stereo and binaural AAC/ALAC PCM before
 * DefaultAudioSink writes to AudioTrack. Stock Sound Check and AudioTrack both
 * clamp gain at 1.0, so boosting above stock requires PCM scaling.
 */
public final class SoundCheckTarget {
    private static final String TAG = "VoidhackSoundCheck";
    private static final String PREFS = "voidhack_binaural";
    private static final String KEY_TARGET_LUFS = "soundcheck_target_lufs";

    private static final Map<Object, SinkState> SINKS = new WeakHashMap<>();
    private static final Map<Object, WeakReference<Object>> ACTIVE_FORMATS = new WeakHashMap<>();
    private static final Map<Class<?>, RendererFields> RENDERER_FIELDS = new ConcurrentHashMap<>();
    private static volatile SharedPreferences preferences;
    private static volatile float targetLufs = SoundCheckTargetPolicy.DEFAULT_TARGET_LUFS;
    private static volatile Field formatMime;
    private static volatile Field formatCodecs;
    private static volatile Field formatLoudness;
    private static volatile Method getAudioGroupId;

    private SoundCheckTarget() {}

    public static void initialize(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        targetLufs = clampTarget(preferences.getFloat(KEY_TARGET_LUFS,
                SoundCheckTargetPolicy.DEFAULT_TARGET_LUFS));
    }

    public static float targetLufs() {
        return targetLufs;
    }

    static float[] targetOptions() {
        return SoundCheckTargetPolicy.TARGET_OPTIONS.clone();
    }

    public static String targetLabel(float lufs) {
        return String.format(Locale.ROOT, "%.0f LUFS", lufs);
    }

    public static void setTargetLufs(Context context, float lufs) {
        float next = clampTarget(lufs);
        targetLufs = next;
        SharedPreferences prefs = preferences;
        if (prefs == null && context != null) {
            prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            preferences = prefs;
        }
        if (prefs != null) prefs.edit().putFloat(KEY_TARGET_LUFS, next).apply();
        refreshActiveRenderers();
    }

    public static void onSinkConfigure(Object sink, int inputEncoding) {
        if (!AudioQualityFeatures.soundCheckTarget() || sink == null) return;
        synchronized (SINKS) {
            SinkState state = SINKS.get(sink);
            if (state == null) {
                state = new SinkState();
                SINKS.put(sink, state);
            }
            state.encoding = inputEncoding;
            state.gain = 1.0f;
        }
    }

    public static void applyRenderer(Object renderer, Object format) {
        if (!AudioQualityFeatures.soundCheckTarget() || renderer == null) return;
        try {
            RendererFields fields = fieldsFor(renderer.getClass());
            Object sink = fields.audioSink.get(renderer);
            if (sink == null) return;
            boolean enabled = fields.soundCheckEnabled != null && fields.soundCheckEnabled.getBoolean(renderer);
            String mime = null;
            String codecs = null;
            String group = null;
            float loudness = Float.NaN;
            if (format != null) {
                Field mimeField = formatMime();
                Field codecsField = formatCodecs();
                Field loudnessField = formatLoudness();
                if (mimeField != null) mime = (String) mimeField.get(format);
                if (codecsField != null) codecs = (String) codecsField.get(format);
                if (loudnessField != null) loudness = loudnessField.getFloat(format);
                group = audioGroup(format);
            }
            boolean targeted = enabled && SoundCheckTargetPolicy.isTargetFormat(mime, codecs);
            float gain = targeted
                    ? SoundCheckTargetPolicy.gain(true, mime, codecs, group, loudness, targetLufs)
                    : 1.0f;
            if (fields.soundCheckGain != null) {
                if (targeted) fields.soundCheckGain.setFloat(renderer, 1.0f);
                else if (!enabled || format == null) fields.soundCheckGain.setFloat(renderer, 1.0f);
            }
            synchronized (SINKS) {
                SinkState state = SINKS.get(sink);
                if (state == null) {
                    state = new SinkState();
                    SINKS.put(sink, state);
                }
                state.gain = gain;
            }
            synchronized (ACTIVE_FORMATS) {
                if (format == null) ACTIVE_FORMATS.remove(renderer);
                else ACTIVE_FORMATS.put(renderer, new WeakReference<>(format));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Could not apply binaural Sound Check gain", t);
        }
    }

    public static void applyPcmGain(Object sink, ByteBuffer buffer) {
        if (!AudioQualityFeatures.soundCheckTarget() || sink == null
                || buffer == null || !buffer.hasRemaining()) return;
        if (AudioQualityMonitor.isBitPerfectActive()) return;
        float gain;
        int encoding;
        synchronized (SINKS) {
            SinkState state = SINKS.get(sink);
            if (state == null) return;
            gain = state.gain;
            encoding = state.encoding;
        }
        if (Math.abs(gain - 1.0f) < 0.00001f) return;
        try {
            SoundCheckTargetPolicy.scalePcm(buffer, encoding, gain);
        } catch (Throwable t) {
            Log.w(TAG, "Could not scale binaural PCM", t);
            synchronized (SINKS) {
                SinkState state = SINKS.get(sink);
                if (state != null) state.gain = 1.0f;
            }
        }
    }

    private static void refreshActiveRenderers() {
        List<Object[]> snapshot = new ArrayList<>();
        synchronized (ACTIVE_FORMATS) {
            for (Map.Entry<Object, WeakReference<Object>> entry : ACTIVE_FORMATS.entrySet()) {
                Object renderer = entry.getKey();
                Object format = entry.getValue() == null ? null : entry.getValue().get();
                if (renderer != null) snapshot.add(new Object[]{renderer, format});
            }
        }
        for (Object[] pair : snapshot) applyRenderer(pair[0], pair[1]);
    }

    private static float clampTarget(float lufs) {
        if (Float.isNaN(lufs) || Float.isInfinite(lufs)) return SoundCheckTargetPolicy.DEFAULT_TARGET_LUFS;
        float best = SoundCheckTargetPolicy.DEFAULT_TARGET_LUFS;
        float distance = Math.abs(lufs - best);
        for (float option : SoundCheckTargetPolicy.TARGET_OPTIONS) {
            float candidate = Math.abs(lufs - option);
            if (candidate < distance) {
                best = option;
                distance = candidate;
            }
        }
        return best;
    }

    private static RendererFields fieldsFor(Class<?> type) {
        RendererFields cached = RENDERER_FIELDS.get(type);
        if (cached != null) return cached;
        Field audioSink = findField(type, "audioSink");
        Field soundCheckEnabled = findField(type, "isSoundCheckEnabled");
        Field soundCheckGain = findField(type, "soundCheckGain");
        if (audioSink == null || soundCheckEnabled == null || soundCheckGain == null) {
            throw new IllegalStateException("Incomplete renderer fields on " + type.getName());
        }
        RendererFields fields = new RendererFields(audioSink, soundCheckEnabled, soundCheckGain);
        RENDERER_FIELDS.put(type, fields);
        return fields;
    }

    private static Field findField(Class<?> type, String name) {
        Class<?> current = type;
        while (current != null) {
            try {
                Field field = current.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Field formatMime() {
        Field cached = formatMime;
        if (cached != null) return cached;
        try {
            Field field = Class.forName("com.google.android.exoplayer2.Format").getField("sampleMimeType");
            field.setAccessible(true);
            formatMime = field;
            return field;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field formatCodecs() {
        Field cached = formatCodecs;
        if (cached != null) return cached;
        try {
            Field field = Class.forName("com.google.android.exoplayer2.Format").getField("codecs");
            field.setAccessible(true);
            formatCodecs = field;
            return field;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field formatLoudness() {
        Field cached = formatLoudness;
        if (cached != null) return cached;
        try {
            Field field = Class.forName("com.google.android.exoplayer2.Format").getField("loudness");
            field.setAccessible(true);
            formatLoudness = field;
            return field;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String audioGroup(Object format) {
        if (format == null) return null;
        try {
            Method method = getAudioGroupId;
            if (method == null) {
                Class<?> formatType = Class.forName("com.google.android.exoplayer2.Format");
                Class<?> util = Class.forName("com.apple.android.music.playback.util.MediaPlayerUtil");
                method = util.getMethod("getAudioGroupIdFromFormat", formatType);
                getAudioGroupId = method;
            }
            Object value = method.invoke(null, format);
            return value instanceof String ? (String) value : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class SinkState {
        int encoding;
        float gain = 1.0f;
    }

    private static final class RendererFields {
        final Field audioSink;
        final Field soundCheckEnabled;
        final Field soundCheckGain;

        RendererFields(Field audioSink, Field soundCheckEnabled, Field soundCheckGain) {
            this.audioSink = audioSink;
            this.soundCheckEnabled = soundCheckEnabled;
            this.soundCheckGain = soundCheckGain;
        }
    }
}
