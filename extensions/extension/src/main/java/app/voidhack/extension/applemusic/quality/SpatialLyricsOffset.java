package app.voidhack.extension.applemusic.quality;

import java.util.WeakHashMap;

/**
 * Tracks native vs. effective spatial TTML {@code lyricOffset} state per
 * {@code SongInfoTimeProcessor} so binaural renditions respect spatial offsets
 * without disturbing Dolby Atmos or stereo playback.
 */
final class SpatialLyricsOffset {
    static final int NO_CHANGE = -1;

    private static final class State {
        boolean nativeApply;
        Boolean lastApplied;
    }

    private final WeakHashMap<Object, State> states = new WeakHashMap<>();

    synchronized boolean onNativeApply(Object processor, boolean nativeApply, boolean playingBinaural) {
        boolean effective = nativeApply || playingBinaural;
        if (processor != null) {
            State state = states.get(processor);
            if (state == null) {
                state = new State();
                states.put(processor, state);
            }
            state.nativeApply = nativeApply;
            state.lastApplied = effective;
        }
        return effective;
    }

    synchronized int syncBeforeProcess(Object processor, boolean playingBinaural) {
        if (processor == null) return NO_CHANGE;
        State state = states.get(processor);
        if (state == null) {
            if (!playingBinaural) return NO_CHANGE;
            state = new State();
            states.put(processor, state);
        }
        boolean effective = state.nativeApply || playingBinaural;
        if (state.lastApplied != null && state.lastApplied == effective) {
            return NO_CHANGE;
        }
        state.lastApplied = effective;
        return effective ? 1 : 0;
    }
}
