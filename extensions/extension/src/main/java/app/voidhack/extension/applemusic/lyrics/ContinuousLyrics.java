package app.voidhack.extension.applemusic.lyrics;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.util.Log;
import android.util.SparseArray;
import android.view.View;
import android.view.ViewGroup;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runtime coordinator for "Continuous lyrics across tracks".
 *
 * Preloads the next track's synced TTML below the current track's songwriters
 * footer, keeps the previous track above for click-to-seek, shifts the native
 * TTML time processor across handoffs and crossfades, and formats inter-song
 * songwriters footers with spacing.
 */
public final class ContinuousLyrics {
    private static final String TAG = "AppleMusicContinuousLyrics";

    private static final int MAX_TTML_CACHE_ENTRIES = 24;
    private static final int MAX_CROSSFADE_ENTRIES = 32;
    private static final int FOOTER_PADDING_TAG_KEY = 0x56484346;
    private static final int INTER_SONG_TOP_DP = 12;
    private static final int INTER_SONG_BOTTOM_DP = 56;
    private static final long PREFETCH_TIMEOUT_SEC = 15L;

    private static final String META_MEDIA_ID =
            "com.apple.android.music.playback.metadata.METADATA_KEY_MEDIA_ID";
    private static final String META_PERSISTENT_ID =
            "com.apple.android.music.playback.metadata.PERSISTENT_ID";
    private static final String META_ITEM_QUEUE_ID =
            "com.apple.android.music.playback.metadata.ITEM_QUEUE_ID";
    private static final String META_HAS_LYRICS =
            "com.apple.android.music.playback.metadata.HAS_LYRICS";
    private static final String META_OFFLINE_LYRICS_PATH =
            "com.apple.android.music.playback.metadata.OFFLINE_LYRICS_FILE_PATH";
    private static final String META_DURATION =
            "com.apple.android.music.playback.metadata.METADATA_KEY_DURATION";
    private static final String META_ANDROID_DURATION = "android.media.metadata.DURATION";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService PREFETCH_EXECUTOR = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "vh-continuous-lyrics-prefetch");
        t.setDaemon(true);
        return t;
    });

    private static final Map<Long, String> TTML_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<Long, String>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
                    return size() > MAX_TTML_CACHE_ENTRIES;
                }
            });

    private static final Map<String, Long> CROSSFADE_OFFSETS = Collections.synchronizedMap(
            new LinkedHashMap<String, Long>(48, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_CROSSFADE_ENTRIES;
                }
            });

    private static final List<CrossfadePlan> CROSSFADE_PLANS =
            Collections.synchronizedList(new ArrayList<>());

    private static final class CrossfadePlan {
        final Set<Long> leadIds;
        final Set<Long> followIds;
        final long offsetMs;

        CrossfadePlan(Set<Long> leadIds, Set<Long> followIds, long offsetMs) {
            this.leadIds = leadIds;
            this.followIds = followIds;
            this.offsetMs = offsetMs;
        }
    }


    private static final Map<List<String>, List<java.util.function.Consumer<String>>> PREFETCH_WAITERS =
            new LinkedHashMap<>();
    private static final Map<List<String>, String> PREFETCH_CACHE = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<List<String>, String> eldest) {
            return size() > MAX_TTML_CACHE_ENTRIES;
        }
    };

    private static final Map<Object, ActiveMerged> MERGED_BY_SONG_PTR =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, java.lang.ref.WeakReference<Object>> FRAGMENTS_BY_VIEW_MODEL =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, FragmentSession> SESSIONS =
            Collections.synchronizedMap(new WeakHashMap<>());

    // Cached reflection handles
    private static volatile Class<?> cachedSongInfoPtrClass;
    private static volatile Class<?> cachedTimedBaseClass;
    private static volatile Field cachedFragmentSongPtrField;
    private static volatile Field cachedFragmentAdapterField;
    private static volatile Field cachedFragmentWordAdapterField;
    private static volatile Field cachedFragmentLineAdapterField;
    private static volatile Field cachedFragmentLayoutMgrField;
    private static volatile Field cachedFragmentHandlerField;
    private static volatile Field cachedFragmentPlaybackItemField;
    private static volatile Field cachedFragmentBindingField;
    private static volatile Field cachedBindingRecyclerField;
    private static volatile Method cachedFragmentProcessEventsMethod;
    private static volatile boolean fragmentReflectionInit;

    private static volatile Class<?> cachedContinuationClass;
    private static volatile Object cachedEmptyCoroutineContext;

    private ContinuousLyrics() {}

    /**
     * Flipped to {@code true} by {@code LyricsContinuousPatch}.
     */
    public static boolean isEnabled() {
        return false;
    }

    // -------------------------------------------------------------------------
    // Patch-wired bridges (bodies replaced by LyricsContinuousPatch)
    // -------------------------------------------------------------------------

    private static Object fetchLyricsApi(
            String adamId, String[] langs, String[] scripts, Object continuation) {
        return null;
    }

    private static void notifyAdapterChanged(Object adapter, int positionStart, int itemCount) {
    }

    private static void notifyAdapterInserted(Object adapter, int positionStart, int itemCount) {
    }

    private static void notifyAdapterRemoved(Object adapter, int positionStart, int itemCount) {
    }

    private static CharSequence formatNativeWriters(Object songInfoPtr) {
        return null;
    }

    // -------------------------------------------------------------------------
    // Data holders
    // -------------------------------------------------------------------------

    private static final java.util.concurrent.atomic.AtomicLong NEXT_OCCURRENCE = new java.util.concurrent.atomic.AtomicLong();

    private static final class TrackInfo {
        final long adamId;
        long occurrence = NEXT_OCCURRENCE.incrementAndGet();
        final long queueId;
        final int timelineIndex;
        final long durationMs;
        final String ttml;
        final String lyricsId;
        final String script;
        final boolean hasLyrics;
        final String offlinePath;

        TrackInfo(
                long adamId,
                long queueId,
                int timelineIndex,
                long durationMs,
                String ttml,
                String lyricsId,
                String script,
                boolean hasLyrics,
                String offlinePath) {
            this.adamId = adamId;
            this.queueId = queueId;
            this.timelineIndex = timelineIndex;
            this.durationMs = durationMs;
            this.ttml = ttml;
            this.lyricsId = lyricsId == null ? "" : lyricsId;
            this.script = script;
            this.hasLyrics = hasLyrics;
            this.offlinePath = offlinePath;
        }

        TrackInfo withTtml(String newTtml) {
            TrackInfo copy = new TrackInfo(
                    adamId, queueId, timelineIndex, durationMs, newTtml,
                    lyricsId, script, hasLyrics, offlinePath);
            copy.occurrence = occurrence;
            return copy;
        }
    }

    private static final class ActiveMerged {
        final ContinuousLyricsPolicy.MergedLyrics layout;
        volatile long activeAdamId;
        volatile long activeClockOffsetMs;
        volatile int activeSegmentIndex;
        final long currentToNextOffsetMs;
        final List<TrackInfo> tracks;
        SparseArray<AlignmentProfile> alignment;

        ActiveMerged(
                ContinuousLyricsPolicy.MergedLyrics layout,
                long activeAdamId,
                long activeClockOffsetMs,
                int activeSegmentIndex,
                long currentToNextOffsetMs, List<TrackInfo> tracks) {
            this.layout = layout;
            this.activeAdamId = activeAdamId;
            this.activeClockOffsetMs = activeClockOffsetMs;
            this.activeSegmentIndex = activeSegmentIndex;
            this.currentToNextOffsetMs = currentToNextOffsetMs;
            this.tracks = tracks;
        }
    }

    private static final class FragmentSession {
        TrackInfo prevTrack;
        TrackInfo curTrack;
        TrackInfo nextTrack;
        TrackInfo pendingNext;
        int mergeGeneration;
        Runnable pendingLayout;
        Set<Integer> holdRendererFor;
        Runnable pendingRenderer;
        boolean awaitingWordLine;
        int prefetchToken;
    }

    // -------------------------------------------------------------------------
    // Public hooks
    // -------------------------------------------------------------------------

    public static void rememberOriginalTtml(String ttml, Object songInfoPtr) {
        if (!isEnabled() || ttml == null || ttml.trim().isEmpty() || songInfoPtr == null) return;
        long adamId = LrclibReflection.getSongInfoAdamId(songInfoPtr);
        if (adamId > 0L) {
            TTML_CACHE.put(adamId, ttml);
        }
    }

    public static void onLyricsRendered(Object fragment, Object songInfoPtr) {
        if (!isEnabled() || fragment == null || songInfoPtr == null) return;
        if (MERGED_BY_SONG_PTR.containsKey(songInfoPtr)) return;

        try {
            if (getFragmentSongInfoPtr(fragment) != songInfoPtr) return;
            long timing = LrclibReflection.getSongInfoTiming(songInfoPtr);
            if (timing != 1L && timing != 2L) return; // Only line-synced or word-synced lyrics

            long adamId = LrclibReflection.getSongInfoAdamId(songInfoPtr);
            if (adamId <= 0L) return;

            String origTtml = displayedTtml(songInfoPtr);
            if (origTtml != null && !origTtml.trim().isEmpty()) {
                TTML_CACHE.put(adamId, origTtml);
            } else {
                origTtml = TTML_CACHE.get(adamId);
            }
            if (origTtml == null || origTtml.trim().isEmpty()) return;

            Object mediaBrowser = LrclibReflection.getMediaBrowser(fragment);
            if (mediaBrowser == null) return;

            Object timeline = callNoArgs(mediaBrowser, "getCurrentTimeline");
            int curIdx = asInt(callNoArgs(mediaBrowser, "Q"), -1);
            int windowCount = timeline != null ? asInt(callNoArgs(timeline, "o"), 0) : 0;
            int repeatMode = asInt(callNoArgs(mediaBrowser, "getRepeatMode"), 0);

            long queueId = getSongInfoQueueId(songInfoPtr);
            String lyricsId = LrclibReflection.getSongInfoLyricsId(songInfoPtr);
            String script = getSongInfoScript(songInfoPtr);
            long winDurMs = readWindowDurationMs(timeline, curIdx, windowCount);
            long mbDurMs = readMediaBrowserDurationMs(mediaBrowser);
            long playerDurMs = readPlayerDurationMs(mediaBrowser, mbDurMs > 0L ? mbDurMs : winDurMs);
            long itemDurMs = readPlaybackItemDurationMs(fragment);
            long estDurMs = estimateDurationFromSongInfo(songInfoPtr);
            long nativeSongDurMs = readNativeSongDurationMs(songInfoPtr);
            long curDurationMs = playerDurMs > 0L ? playerDurMs
                    : mbDurMs > 0L ? mbDurMs
                    : winDurMs > 0L ? winDurMs
                    : itemDurMs > 0L ? itemDurMs
                    : estDurMs > 0L ? estDurMs
                    : nativeSongDurMs;

            TrackInfo curInfo = new TrackInfo(
                    adamId, queueId, curIdx, curDurationMs, origTtml,
                    lyricsId, script, true, null);

            FragmentSession session = getOrCreateSession(fragment);
            boolean sameCurrent = sameOccurrence(session.curTrack, curInfo);
            if (sameCurrent) {
                // A native u2() re-render replaced the merged adapter with the unmerged SongInfoPtr.
                // Preserve prev/next and in-flight prefetch state, then immediately reattach our layout.
                curInfo = new TrackInfo(
                        adamId,
                        queueId != 0L ? queueId : session.curTrack.queueId,
                        curIdx >= 0 ? curIdx : session.curTrack.timelineIndex,
                        curDurationMs > 0L ? curDurationMs : session.curTrack.durationMs,
                        origTtml,
                        !lyricsId.isEmpty() ? lyricsId : session.curTrack.lyricsId,
                        script != null ? script : session.curTrack.script,
                        true,
                        session.curTrack.offlinePath);
                curInfo.occurrence = session.curTrack.occurrence;
                session.curTrack = curInfo;
                if (session.prevTrack != null || session.nextTrack != null) {
                    rebuildAndAttachMerged(fragment, session, session.prefetchToken);
                }
                if (session.nextTrack == null) {
                    scheduleNextTrackForSession(
                            fragment, session, mediaBrowser, timeline, curIdx, windowCount, repeatMode,
                            session.prefetchToken);
                }
                return;
            }

            TrackInfo sessionPrev = session.curTrack != null
                    && session.curTrack.adamId != adamId
                    && session.curTrack.ttml != null ? session.curTrack : null;
            TrackInfo prevCandidate = null;
            if (curIdx > 0 && timeline != null && curIdx - 1 < windowCount) {
                TrackInfo prevMeta = readTimelineTrack(timeline, curIdx - 1);
                if (prevMeta != null && prevMeta.adamId > 0L && prevMeta.adamId != adamId) {
                    String cachedPrev = TTML_CACHE.get(prevMeta.adamId);
                    if (cachedPrev != null) {
                        prevCandidate = prevMeta.withTtml(cachedPrev);
                    } else if (sessionPrev != null && sessionPrev.adamId == prevMeta.adamId) {
                        prevCandidate = sessionPrev;
                    }
                }
                if (prevCandidate == null && sessionPrev != null
                        && sessionPrev.timelineIndex == curIdx - 1) {
                    prevCandidate = sessionPrev;
                }
            } else if (sessionPrev != null && sessionPrev.timelineIndex == curIdx - 1) {
                prevCandidate = sessionPrev;
            }

            session.prevTrack = prevCandidate;
            session.curTrack = curInfo;
            session.nextTrack = null;
            session.pendingNext = null;
            int token = ++session.prefetchToken;

            // Immediately attach [prev?, current] so stale/unmerged native content never lingers.
            rebuildAndAttachMerged(fragment, session, token);
            scheduleNextTrackForSession(fragment, session, mediaBrowser, timeline, curIdx, windowCount, repeatMode, token);
        } catch (Throwable t) {
            Log.w(TAG, "onLyricsRendered failed", t);
        }
    }

    public static void onTimelineChanged(Object fragment, Object timeline) {
        if (!isEnabled() || fragment == null || timeline == null) return;
        try {
            FragmentSession session = SESSIONS.get(fragment);
            if (session == null || session.curTrack == null || session.curTrack.ttml == null) return;

            Object browser = LrclibReflection.getMediaBrowser(fragment);
            int currentIndex = asInt(callNoArgs(browser, "Q"), -1);
            TrackInfo timelineCurrent = readTimelineTrack(timeline, currentIndex);
            if (timelineCurrent == null) return;

            long fragmentAdamId = readFragmentPlaybackItemId(fragment);
            long fragmentQueueId = asLong(callNoArgs(getFragmentPlaybackItem(fragment), "getQueueId"), 0L);
            if (timelineCurrent.adamId != fragmentAdamId || (timelineCurrent.queueId != 0L
                    && fragmentQueueId != 0L && timelineCurrent.queueId != fragmentQueueId)) return;
            Object songPtr = getFragmentSongInfoPtr(fragment);
            ActiveMerged active = MERGED_BY_SONG_PTR.get(songPtr);
            if (active == null) {
                if (session.curTrack.adamId != fragmentAdamId) return;
            } else {
                int index = active.layout.findOccurrence(fragmentAdamId, fragmentQueueId);
                if (index < 0) return; // The native track-change callback owns unrelated resets.
                promote(fragment, session, songPtr, active, index, fragmentQueueId);
            }

            int count = asInt(callNoArgs(timeline, "o"), 0);
            int repeat = asInt(callNoArgs(browser, "getRepeatMode"), 0);
            TrackInfo next = readTimelineTrack(timeline, computeNextIndex(currentIndex, count, repeat));
            if (!sameOccurrence(next, session.pendingNext)) session.pendingNext = null;
            if (next == null || !next.hasLyrics || sameOccurrence(next, session.curTrack)) {
                if (session.nextTrack != null) {
                    session.nextTrack = null;
                    rebuildAndAttachMerged(fragment, session, session.prefetchToken);
                }
                return;
            }
            scheduleNextTrackForSession(fragment, session, browser, timeline,
                    currentIndex, count, repeat, session.prefetchToken);
        } catch (Throwable t) {
            Log.w(TAG, "onTimelineChanged failed", t);
        }
    }

    public static void onCrossfadePlanned(Object fadeOutItem, Object fadeInItem, float secondTrackOffsetSec) {
        if (!isEnabled()) return;
        try {
            Set<Long> leadIds = extractPlayerMediaItemIds(fadeOutItem);
            Set<Long> followIds = extractPlayerMediaItemIds(fadeInItem);
            long offsetMs = Math.round(secondTrackOffsetSec * 1000.0f);
            if (leadIds.isEmpty() || followIds.isEmpty() || offsetMs <= 0L) return;

            boolean unchanged = false;
            synchronized (CROSSFADE_PLANS) {
                for (int i = CROSSFADE_PLANS.size() - 1; i >= 0; i--) {
                    CrossfadePlan p = CROSSFADE_PLANS.get(i);
                    if (p.leadIds.equals(leadIds) && p.followIds.equals(followIds)) {
                        if (p.offsetMs == offsetMs) unchanged = true;
                        CROSSFADE_PLANS.remove(i);
                    }
                }
                CROSSFADE_PLANS.add(0, new CrossfadePlan(leadIds, followIds, offsetMs));
                while (CROSSFADE_PLANS.size() > MAX_CROSSFADE_ENTRIES) {
                    CROSSFADE_PLANS.remove(CROSSFADE_PLANS.size() - 1);
                }
            }
            for (long l : leadIds) {
                for (long f : followIds) {
                    CROSSFADE_OFFSETS.put(l + ":" + f, offsetMs);
                }
            }
            if (unchanged) return;

            final Set<Long> leadSnapshot = new LinkedHashSet<>(leadIds);
            final Set<Long> followSnapshot = new LinkedHashSet<>(followIds);
            MAIN.post(() -> refreshCrossfadeOffsetIfActive(leadSnapshot, followSnapshot, offsetMs));
        } catch (Throwable t) {
            Log.w(TAG, "onCrossfadePlanned failed", t);
        }
    }

    public static boolean onTrackChangedInFragment(Object fragment) {
        if (!isEnabled() || fragment == null) return false;
        try {
            Object item = getFragmentPlaybackItem(fragment);
            long adamId = readFragmentPlaybackItemId(fragment);
            long queueId = asLong(callNoArgs(item, "getQueueId"), 0L);
            Object songPtr = getFragmentSongInfoPtr(fragment);
            ActiveMerged active = MERGED_BY_SONG_PTR.get(songPtr);
            FragmentSession session = SESSIONS.get(fragment);
            if (active == null || session == null) return false;
            int index = active.layout.findOccurrence(adamId, queueId);
            if (index < 0) {
                invalidateSession(fragment);
                return false;
            }
            promote(fragment, session, songPtr, active, index, queueId);
            Object browser = LrclibReflection.getMediaBrowser(fragment);
            Object timeline = callNoArgs(browser, "getCurrentTimeline");
            if (timeline != null) onTimelineChanged(fragment, timeline);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Track handoff failed", e);
            return false;
        }
    }

    private static void promote(Object fragment, FragmentSession session, Object songPtr,
            ActiveMerged active, int index, long queueId) throws Exception {
        if (active.activeSegmentIndex == index) return;

        TrackInfo track = active.tracks.get(index);
        ContinuousLyricsPolicy.TrackSegmentSpan segment = active.layout.segments.get(index);
        Object nativeSong = callNoArgs(songPtr, "get");
        callOneArg(nativeSong, "setAdamId", long.class, track.adamId);
        callOneArg(nativeSong, "setQueueId", long.class, queueId != 0L ? queueId : track.queueId);
        active.activeAdamId = track.adamId;
        active.activeClockOffsetMs = segment.startOffsetMs;
        active.activeSegmentIndex = index;
        session.prevTrack = index > 0 ? active.tracks.get(index - 1) : null;
        session.curTrack = track;
        session.nextTrack = index + 1 < active.tracks.size() ? active.tracks.get(index + 1) : null;
        session.pendingNext = null;
        session.prefetchToken++;
        session.mergeGeneration++;
        session.pendingLayout = null;
        session.holdRendererFor = null;
        session.pendingRenderer = null;

        Object adapter = getFragmentAdapter(fragment);
        Object desired = selectAdapterForSegment(fragment, active, adapter);
        ViewGroup recycler = getFragmentRecyclerView(fragment);
        if (recycler != null && adapter != null && desired != adapter) {
            boolean toWord = isWordAdapterClass(desired.getClass());
            Set<Integer> lit = activeLineIds(adapter, false);
            Set<Integer> genuineWords = new LinkedHashSet<>(lit);
            genuineWords.removeIf(line -> ContinuousLyricsPolicy.isSyntheticWordLine(active.layout, line));
            if (toWord || !ContinuousLyricsPolicy.rendererReady(active.layout, index, false, genuineWords, lit)) {
                session.holdRendererFor = genuineWords;
                session.awaitingWordLine = toWord;
                session.pendingRenderer = () -> {
                    try {
                        if (getFragmentSongInfoPtr(fragment) == songPtr
                                && getFragmentAdapter(fragment) == adapter) {
                            switchAdapterForMerged(fragment, recycler, adapter, desired, songPtr, active, false);
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Could not switch lyric timing mode", e);
                    }
                };
                triggerProcessEvents(fragment);
                return;
            }
            switchAdapterForMerged(fragment, recycler, adapter, desired, songPtr, active, true);
        } else {
            triggerProcessEvents(fragment);
        }
    }

    public static void onDestroyView(Object fragment) {
        if (!isEnabled()) return;
        invalidateSession(fragment);
        SESSIONS.remove(fragment);
    }

    public static boolean isSyntheticWordHighlight(Object viewModel, int lineId) {
        if (!isEnabled()) return false;
        java.lang.ref.WeakReference<Object> owner = FRAGMENTS_BY_VIEW_MODEL.get(viewModel);
        Object fragment = owner == null ? null : owner.get();
        if (fragment == null) return false;
        ActiveMerged active = MERGED_BY_SONG_PTR.get(getFragmentSongInfoPtr(fragment));
        return active != null && ContinuousLyricsPolicy.isSyntheticWordLine(active.layout, lineId);
    }

    public static boolean keepAttachedLyrics(Object fragment, Object incoming) {
        if (!isEnabled() || incoming == null) return false;
        FragmentSession session = SESSIONS.get(fragment);
        if (session == null || session.curTrack == null) return false;
        Object songPtr = getFragmentSongInfoPtr(fragment);
        if (MERGED_BY_SONG_PTR.get(songPtr) == null) return false;
        ViewGroup recycler = getFragmentRecyclerView(fragment);
        Object adapter = getFragmentAdapter(fragment);
        if (recycler == null || adapter == null || callNoArgs(recycler, "getAdapter") != adapter) return false;
        TrackInfo current = session.curTrack;
        long adamId = LrclibReflection.getSongInfoAdamId(incoming);
        long queueId = getSongInfoQueueId(incoming);
        String revision = displayedTtml(incoming);
        String lyricsId = LrclibReflection.getSongInfoLyricsId(incoming);
        return adamId == current.adamId && adamId == readFragmentPlaybackItemId(fragment)
                && (queueId == 0L || current.queueId == 0L || queueId == current.queueId)
                && revision != null && revision.equals(current.ttml)
                && java.util.Objects.equals(getSongInfoScript(incoming), current.script)
                && (current.lyricsId.isEmpty() || current.lyricsId.equals(lyricsId));
    }

    private static String displayedTtml(Object ptr) {
        String displayed = LyricsLineEditor.displayedTtml(ptr);
        return displayed != null ? displayed : OfficialLyricsPronunciation.getOriginalTtml(ptr);
    }
    private static final class LineDispatch {
        final java.lang.ref.WeakReference<Object> fragment;
        final Object songPtr;

        LineDispatch(Object fragment, Object songPtr) {
            this.fragment = new java.lang.ref.WeakReference<>(fragment);
            this.songPtr = songPtr;
        }
    }

    private static final Map<Object, LineDispatch> LINE_DISPATCHES =
            Collections.synchronizedMap(new WeakHashMap<>());

    public static void rememberLineDispatch(Object dispatch, Object listener) {
        Object fragment = getField(listener, "this$0");
        if (fragment == null) {
            try {
                Class<?> fragmentClass = Class.forName(
                        "com.apple.android.music.player.fragment.PlayerLyricsViewFragment");
                Field owner = findFieldByType(listener.getClass(), fragmentClass);
                if (owner != null) fragment = owner.get(listener);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        if (fragment == null) return;
        Object ptr = getFragmentSongInfoPtr(fragment);
        if (MERGED_BY_SONG_PTR.get(ptr) != null) LINE_DISPATCHES.put(dispatch, new LineDispatch(fragment, ptr));
    }

    public static boolean isCurrentLineDispatch(Object dispatch) {
        LineDispatch source = LINE_DISPATCHES.get(dispatch);
        if (source == null) return true;
        Object fragment = source.fragment.get();
        FragmentSession session = fragment == null ? null : SESSIONS.get(fragment);
        if (session == null || source.songPtr != getFragmentSongInfoPtr(fragment)) return false;

        ActiveMerged active = MERGED_BY_SONG_PTR.get(source.songPtr);
        if (session.pendingRenderer != null && active != null
                && getField(dispatch, "a") instanceof List<?> lines
                && ContinuousLyricsPolicy.rendererReady(active.layout, active.activeSegmentIndex,
                        session.awaitingWordLine, session.holdRendererFor, lines)) {
            Runnable switchRenderer = session.pendingRenderer;
            session.pendingRenderer = null;
            session.holdRendererFor = null;
            switchRenderer.run();
            if (session.pendingLayout != null) {
                int generation = session.mergeGeneration;
                MAIN.post(() -> publishWhenSafe(fragment, session, generation));
            }
        }
        return true;
    }
    public static long getClockOffsetMs(Object songInfoPtr) {
        if (!isEnabled() || songInfoPtr == null) return 0L;
        ActiveMerged active = MERGED_BY_SONG_PTR.get(songInfoPtr);
        return active != null ? active.activeClockOffsetMs : 0L;
    }

    public static long unshiftDeadlineMs(long deadlineMs, long offsetMs) {
        return ContinuousLyricsPolicy.unshiftDeadline(deadlineMs, offsetMs);
    }

    public static long shiftPlaybackPosition(Object adapterOrFragment, long posMs) {
        if (!isEnabled() || adapterOrFragment == null) return posMs;
        try {
            Object songPtr = getAdapterSongInfoPtr(adapterOrFragment);
            long offset = getClockOffsetMs(songPtr);
            return offset > 0L ? posMs + offset : posMs;
        } catch (Throwable ignored) {
            return posMs;
        }
    }

    public static boolean isInterSongFooter(Object songInfoPtr, int lineIndex) {
        if (!isEnabled() || songInfoPtr == null || lineIndex < 0) return false;
        ActiveMerged active = MERGED_BY_SONG_PTR.get(songInfoPtr);
        return active != null && active.layout.isInterSongFooterLine(lineIndex);
    }

    public static long getStableItemId(Object songInfoPtr, int adapterPos, int viewType, int lineIndex) {
        if (!isEnabled() || songInfoPtr == null) return Long.MIN_VALUE;
        ActiveMerged active = MERGED_BY_SONG_PTR.get(songInfoPtr);
        if (active == null) return Long.MIN_VALUE;

        var layout = active.layout;
        var seg = layout.findSegmentForLine(lineIndex);
        if (viewType == 1) {
            int index = layout.isInterSongFooterLine(lineIndex)
                    ? layout.segments.indexOf(seg) : active.tracks.size() - 1;
            return (active.tracks.get(index).occurrence << 32) | 0xffffffffL;
        }
        if ((viewType == 3 || viewType == 0) && seg != null) {
            return (active.tracks.get(layout.segments.indexOf(seg)).occurrence << 32)
                    | (lineIndex - seg.firstLineIndex);
        }
        return Long.MIN_VALUE;
    }

    public static boolean bindWritersFooter(
            Object songInfoPtr, Object viewDataBinding, int lineIndex, boolean isInterSong) {
        if (!isEnabled() || viewDataBinding == null) return false;
        try {
            View rootView = getBindingRootView(viewDataBinding);
            if (rootView == null) return false;

            int[] origPadding = (int[]) rootView.getTag(FOOTER_PADDING_TAG_KEY);
            if (origPadding == null) {
                origPadding = new int[]{rootView.getPaddingTop(), rootView.getPaddingBottom()};
                rootView.setTag(FOOTER_PADDING_TAG_KEY, origPadding);
            }

            if (isInterSong) {
                ActiveMerged active = MERGED_BY_SONG_PTR.get(songInfoPtr);
                String writersText = active != null ? active.layout.getFooterTextForLine(lineIndex) : "";
                CharSequence formatted = formatInterSongWriters(rootView.getContext(), writersText);
                callOneArg(viewDataBinding, "p0", CharSequence.class, formatted);
                callOneArg(viewDataBinding, "q0", CharSequence.class, null);
                callOneArg(viewDataBinding, "r0", Drawable.class, null);

                int topPad = origPadding[0] + dpToPx(rootView, INTER_SONG_TOP_DP);
                int bottomPad = origPadding[1] + dpToPx(rootView, INTER_SONG_BOTTOM_DP);
                rootView.setPadding(
                        rootView.getPaddingLeft(), topPad,
                        rootView.getPaddingRight(), bottomPad);
                return true;
            } else {
                if (rootView.getPaddingTop() != origPadding[0]
                        || rootView.getPaddingBottom() != origPadding[1]) {
                    rootView.setPadding(
                            rootView.getPaddingLeft(), origPadding[0],
                            rootView.getPaddingRight(), origPadding[1]);
                }
                return false;
            }
        } catch (Throwable t) {
            Log.w(TAG, "bindWritersFooter failed", t);
            return false;
        }
    }

    private static int pendingClickedLineIndex = -1;

    public static void rememberClickedLineIndex(int lineIndex) {
        pendingClickedLineIndex = lineIndex;
    }

    public static int consumeClickedLineIndex() {
        int idx = pendingClickedLineIndex;
        pendingClickedLineIndex = -1;
        return idx;
    }

    public static boolean onLineClicked(
            Object adapter, Object hyfCallback, int lineIndex, long lineBeginMs) {
        if (!isEnabled() || adapter == null || hyfCallback == null) return false;
        try {
            Object songPtr = getAdapterSongInfoPtr(adapter);
            if (songPtr == null) return false;
            ActiveMerged active = MERGED_BY_SONG_PTR.get(songPtr);
            if (active == null) return false;

            if (active.layout.isInterSongFooterLine(lineIndex)) {
                return true; // Ignore clicks on inter-song writers footer
            }

            ContinuousLyricsPolicy.TrackSegmentSpan seg = active.layout.findSegmentForLine(lineIndex);
            if (seg == null) return false;

            long origMs = active.layout.toOriginalTimeMs(lineIndex, lineBeginMs);
            int relativeIndex = active.layout.segments.indexOf(seg) - active.activeSegmentIndex;
            if (relativeIndex == 0) {
                if (active.activeClockOffsetMs == 0L) {
                    return false; // Stock hyf.G0(lineBeginMs, true) runs untouched
                }
                invokeHyfSeek(hyfCallback, origMs, true);
                return true;
            }

            // Clicked a PREV or NEXT track line -> seek across tracks.
            Object mediaBrowser = callNoArgs(hyfCallback, "getMediaBrowser");
            boolean playWhenReady = mediaBrowser != null
                    ? asBoolean(callNoArgs(mediaBrowser, "getPlayWhenReady"), true)
                    : true;
            // Wait for the confirmed playback change before moving the lyrics clock.
            controllerCrossTrackSeek(seg, relativeIndex, origMs, playWhenReady);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "onLineClicked failed", t);
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Prefetch & merge orchestration
    // -------------------------------------------------------------------------

    private static void scheduleNextTrackForSession(
            Object fragment,
            FragmentSession session,
            Object mediaBrowser,
            Object timeline,
            int curIdx,
            int windowCount,
            int repeatMode,
            int token) {
        if (timeline == null || curIdx < 0 || windowCount <= 0) return;
        int nextIdx = computeNextIndex(curIdx, windowCount, repeatMode);
        if (nextIdx < 0) return;

        TrackInfo nextMeta = readTimelineTrack(timeline, nextIdx);
        if (nextMeta == null || nextMeta.adamId <= 0L || !nextMeta.hasLyrics
                || sameOccurrence(nextMeta, session.curTrack)) return;
        if (sameOccurrence(session.nextTrack, nextMeta)
                || sameOccurrence(session.pendingNext, nextMeta)) return;

        session.pendingNext = nextMeta;
        String[] langs = buildSystemLyricsLanguages(fragment);
        String[] scripts = buildSystemLyricsScripts();
        List<String> key = java.util.Arrays.asList(Long.toString(nextMeta.adamId), nextMeta.offlinePath,
                java.util.Arrays.toString(langs), java.util.Arrays.toString(scripts));
        String cached = PREFETCH_CACHE.get(key);
        if (cached != null) {
            acceptPrefetch(fragment, session, nextMeta, cached);
            return;
        }

        List<java.util.function.Consumer<String>> waiters = PREFETCH_WAITERS.get(key);
        boolean startFetch = waiters == null;
        if (startFetch) {
            waiters = new ArrayList<>();
            PREFETCH_WAITERS.put(key, waiters);
        }
        waiters.add(ttml -> acceptPrefetch(fragment, session, nextMeta, ttml));
        if (!startFetch) return;
        PREFETCH_EXECUTOR.execute(() -> {
            String fetched = fetchTrackTtml(nextMeta, langs, scripts);
            MAIN.post(() -> {
                List<java.util.function.Consumer<String>> subscribers = PREFETCH_WAITERS.remove(key);
                if (fetched != null && !fetched.trim().isEmpty()) PREFETCH_CACHE.put(key, fetched);
                if (subscribers != null) subscribers.forEach(consumer -> consumer.accept(fetched));
            });
        });
    }

    private static void acceptPrefetch(Object fragment, FragmentSession session, TrackInfo request, String ttml) {
        if (SESSIONS.get(fragment) != session || session.pendingNext != request) return;
        session.pendingNext = null;
        if (ttml == null || ttml.trim().isEmpty() || session.curTrack == null) return;
        session.nextTrack = request.withTtml(ttml);
        rebuildAndAttachMerged(fragment, session, session.prefetchToken);
    }

    private static boolean sameOccurrence(TrackInfo a, TrackInfo b) {
        return a != null && b != null && a.adamId == b.adamId
                && (a.queueId != 0L && b.queueId != 0L ? a.queueId == b.queueId
                : a.timelineIndex == b.timelineIndex);
    }
    private static void refreshCrossfadeOffsetIfActive(
            Set<Long> leadIds, Set<Long> followIds, long offsetMs) {
        List<Map.Entry<Object, FragmentSession>> snapshot;
        synchronized (SESSIONS) {
            snapshot = new ArrayList<>(SESSIONS.entrySet());
        }
        for (Map.Entry<Object, FragmentSession> entry : snapshot) {
            Object fragment = entry.getKey();
            FragmentSession session = entry.getValue();
            if (fragment == null || session == null) continue;
            if (session.curTrack == null || session.nextTrack == null) continue;
            if (!leadIds.contains(session.curTrack.adamId)
                    || !followIds.contains(session.nextTrack.adamId)) continue;

            Object songPtr = getFragmentSongInfoPtr(fragment);
            ActiveMerged active = songPtr != null ? MERGED_BY_SONG_PTR.get(songPtr) : null;
            if (active != null && active.currentToNextOffsetMs == offsetMs) continue;

            rebuildAndAttachMerged(fragment, session, session.prefetchToken);
        }
    }

    private static void rebuildAndAttachMerged(Object fragment, FragmentSession session, int token) {
        if (session.prefetchToken != token || session.curTrack == null) return;
        try {
            ensureFragmentReflection(fragment);
            Object adapter = getFragmentAdapter(fragment);
            if (adapter == null) return;
            ViewGroup recycler = getFragmentRecyclerView(fragment);
            if (recycler == null) return;
            Object attachedAdapter = callNoArgs(recycler, "getAdapter");
            if (attachedAdapter != adapter) return; // Static lyrics adapter (v8b) or detached

            ContinuousLyricsPolicy.TrackSegmentInput prevInput = toSegmentInput(
                    session.prevTrack, ContinuousLyricsPolicy.SegmentRole.PREV);
            ContinuousLyricsPolicy.TrackSegmentInput curInput = toSegmentInput(
                    session.curTrack, ContinuousLyricsPolicy.SegmentRole.CURRENT);
            ContinuousLyricsPolicy.TrackSegmentInput nextInput = toSegmentInput(
                    session.nextTrack, ContinuousLyricsPolicy.SegmentRole.NEXT);

            List<ContinuousLyricsPolicy.TrackSegmentInput> window =
                    ContinuousLyricsPolicy.capRollingWindow(prevInput, curInput, nextInput);
            if (window.isEmpty()) return; // Nothing to merge yet

            long prevStep = 0L;
            if (prevInput != null) {
                Long cf = lookupCrossfadeOffset(session.prevTrack, session.curTrack);
                prevStep = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(
                        0L, prevInput.durationMs, cf != null ? cf : 0L);
            }
            long nextStep = 0L;
            if (nextInput != null) {
                Long cf = lookupCrossfadeOffset(session.curTrack, session.nextTrack);
                nextStep = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(
                        0L, curInput.durationMs, cf != null ? cf : 0L);
            }

            ActiveMerged old = MERGED_BY_SONG_PTR.get(getFragmentSongInfoPtr(fragment));
            if (old != null && prevInput != null && old.activeSegmentIndex > 0
                    && old.tracks.get(old.activeSegmentIndex - 1).occurrence == session.prevTrack.occurrence) {
                prevStep = old.activeClockOffsetMs
                        - old.layout.segments.get(old.activeSegmentIndex - 1).startOffsetMs;
            }
            final long prevToCur = prevStep;
            final long curToNext = nextStep;
            if (old != null && old.tracks.size() == window.size()
                    && old.activeSegmentIndex == (prevInput == null ? 0 : 1)
                    && old.currentToNextOffsetMs == curToNext) {
                boolean identical = true;
                for (int i = 0; i < window.size(); i++) {
                    TrackInfo track = old.tracks.get(i);
                    ContinuousLyricsPolicy.TrackSegmentInput input = window.get(i);
                    identical &= track.adamId == input.adamId && track.queueId == input.queueId
                            && track.durationMs == input.durationMs && track.ttml.equals(input.ttml);
                }
                if (identical) return;
            }
            TrackInfo previous = session.prevTrack;
            TrackInfo current = session.curTrack;
            TrackInfo next = session.nextTrack;
            TrackInfo[] byRole = {previous, current, next};
            int generation = ++session.mergeGeneration;
            Object expectedSong = getFragmentSongInfoPtr(fragment);
            session.pendingLayout = null;
            PREFETCH_EXECUTOR.execute(() -> {
                ContinuousLyricsPolicy.MergedLyrics merged =
                        ContinuousLyricsPolicy.mergeTracks(window, prevToCur, curToNext);
                if (merged == null) return;
                List<TrackInfo> tracks = new ArrayList<>(merged.segments.size());
                for (ContinuousLyricsPolicy.TrackSegmentSpan span : merged.segments) {
                    tracks.add(byRole[span.role.ordinal()]);
                }
                MAIN.post(() -> {
                    if (session.mergeGeneration != generation || SESSIONS.get(fragment) != session) return;
                    Runnable publish = () -> {
                        Object currentAdapter = getFragmentAdapter(fragment);
                        if (getFragmentSongInfoPtr(fragment) != expectedSong
                                || currentAdapter == null
                                || callNoArgs(recycler, "getAdapter") != currentAdapter) return;
                        try {
                            Object newSongPtr = LrclibReflection.parseTtmlToSongInfoPtr(
                                    merged.ttml, current.adamId, current.queueId, current.lyricsId, current.script);
                            if (newSongPtr == null) return;
                            int index = merged.segments.indexOf(
                                    merged.findSegmentByRole(ContinuousLyricsPolicy.SegmentRole.CURRENT));
                            ActiveMerged candidate = new ActiveMerged(merged, current.adamId,
                                    merged.segments.get(index).startOffsetMs, index, curToNext, tracks);
                            if (!prepareAlignment(newSongPtr, candidate, currentAdapter)) return;
                            applyMergedToAdapter(fragment, recycler, currentAdapter, session, newSongPtr, candidate);
                        } catch (Exception e) {
                            Log.w(TAG, "Could not attach merged lyrics", e);
                        }
                    };
                    session.pendingLayout = publish;
                    publishWhenSafe(fragment, session, generation);
                });
            });
        } catch (Throwable t) {
            Log.w(TAG, "rebuildAndAttachMerged failed", t);
        }
    }

    private static void publishWhenSafe(Object fragment, FragmentSession session, int generation) {
        if (SESSIONS.get(fragment) != session || session.mergeGeneration != generation
                || session.pendingLayout == null || session.pendingRenderer != null) return;
        Object browser = LrclibReflection.getMediaBrowser(fragment);
        ActiveMerged old = MERGED_BY_SONG_PTR.get(getFragmentSongInfoPtr(fragment));
        ViewGroup recycler = getFragmentRecyclerView(fragment);
        if (recycler == null) return;
        long waitMs = 0L;
        if (old != null && old.activeSegmentIndex > 0
                && asBoolean(callNoArgs(browser, "isPlaying"), false)) {
            ContinuousLyricsPolicy.TrackSegmentSpan prev = old.layout.segments.get(old.activeSegmentIndex - 1);
            long position = old.activeClockOffsetMs + asLong(callNoArgs(browser, "getCurrentPosition"), 0L);
            waitMs = prev.startOffsetMs + prev.durationMs - position;
        }
        if (waitMs > 0L) {
            MAIN.postDelayed(() -> publishWhenSafe(fragment, session, generation), waitMs);
            return;
        }
        if (Boolean.TRUE.equals(callNoArgs(recycler, "isComputingLayout"))
                || asInt(callNoArgs(recycler, "getScrollState"), 0) != 0) {
            recycler.postOnAnimation(() -> publishWhenSafe(fragment, session, generation));
            return;
        }
        Runnable publish = session.pendingLayout;
        session.pendingLayout = null;
        publish.run();
    }

    private static ContinuousLyricsPolicy.TrackSegmentSpan getActiveSegment(ActiveMerged active) {
        if (active == null || active.layout == null || active.layout.segments.isEmpty()) return null;
        List<ContinuousLyricsPolicy.TrackSegmentSpan> segments = active.layout.segments;
        int idx = active.activeSegmentIndex;
        if (idx >= 0 && idx < segments.size()) {
            ContinuousLyricsPolicy.TrackSegmentSpan seg = segments.get(idx);
            if (seg.adamId == active.activeAdamId) return seg;
        }
        ContinuousLyricsPolicy.TrackSegmentSpan byId =
                active.layout.findSegmentByAdamId(active.activeAdamId);
        if (byId != null) return byId;
        return active.layout.findSegmentByRole(ContinuousLyricsPolicy.SegmentRole.CURRENT);
    }

    private static boolean isWordTimingEnabled() {
        try {
            Class<?> lyricsPrefs = Class.forName("o7c");
            int mode = asInt(lyricsPrefs.getMethod("b").invoke(null), 2);
            if (mode == 2) return true;
            if (mode == 1) {
                Class<?> flags = Class.forName("tsf");
                return Boolean.TRUE.equals(flags.getMethod("g").invoke(null));
            }
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static Object selectAdapterForSegment(Object fragment, ActiveMerged active, Object fallback) {
        ContinuousLyricsPolicy.TrackSegmentSpan seg = getActiveSegment(active);
        if (seg == null || fragment == null) return fallback;
        boolean wantWord = seg.wordTiming && isWordTimingEnabled();
        Object desired = wantWord
                ? getFragmentWordAdapter(fragment)
                : getFragmentLineAdapter(fragment);
        return desired != null ? desired : fallback;
    }

    private static void switchAdapterForMerged(
            Object fragment,
            ViewGroup recycler,
            Object oldAdapter,
            Object newAdapter,
            Object newSongPtr,
            ActiveMerged newActive,
            boolean refreshClock) throws Exception {
        Object oldSongPtr = getFragmentSongInfoPtr(fragment);
        ActiveMerged oldActive = oldSongPtr != null ? MERGED_BY_SONG_PTR.get(oldSongPtr) : null;

        int oldInterlude = getAdapterInterludeIndex(oldAdapter);
        Set<Integer> active = activeLineIds(oldAdapter, false);
        Set<Integer> previous = activeLineIds(oldAdapter, true);
        Object layoutMgr = getFragmentLayoutManager(fragment);
        int anchorPos = -1;
        int anchorTopPx = 0;
        if (layoutMgr != null) {
            int first = asInt(callNoArgs(layoutMgr, "e1"), -1);
            int last = asInt(callNoArgs(layoutMgr, "f1"), -1);
            Method findChild = findMethod(layoutMgr.getClass(), "F", int.class);
            Object orientation = getField(layoutMgr, "N");
            Method decoratedStart = orientation == null ? null : findMethod(orientation.getClass(), "b", View.class);
            List<Long> newRows = rowKeys(newActive, -1);
            List<Long> oldRows = oldActive == null ? Collections.emptyList() : rowKeys(oldActive, oldInterlude);
            for (int pos = first; pos >= 0 && pos <= last && findChild != null; pos++) {
                int target = oldActive == null ? pos
                        : pos < oldRows.size() ? newRows.indexOf(oldRows.get(pos)) : -1;
                if (target < 0 || target >= newRows.size()) continue;
                if (findChild.invoke(layoutMgr, pos) instanceof View child) {
                    anchorPos = target;
                    int top = decoratedStart == null ? child.getTop()
                            : asInt(decoratedStart.invoke(orientation, child), child.getTop());
                    anchorTopPx = top - recycler.getPaddingTop();
                    break;
                }
            }
        }

        try {
            Method cancel = findMethod(oldAdapter.getClass(), "v");
            if (cancel != null) cancel.invoke(oldAdapter);
        } catch (Throwable ignored) {
        }

        // Initialize the target adapter fully before attaching it, mirroring B2's reset path.
        callOneArg(newAdapter, "R", getSongInfoPtrClass(), newSongPtr);
        updateAdapterFields(newAdapter, newSongPtr, newActive.layout);
        if (oldActive != null) {
            if (oldActive != newActive) {
                remapSet(active, oldActive, newActive);
                remapSet(previous, oldActive, newActive);
            }
            seedLineIds(newAdapter, active, false);
            seedLineIds(newAdapter, previous, true);
        }
        copyRendererFlags(oldAdapter, newAdapter);
        Object clock = callNoArgs(getField(fragment, "S0"), "a");
        if (clock != null) {
            boolean word = isWordAdapterClass(newAdapter.getClass());
            callOneArg(clock, "suggestWordOffset", int.class, word ? -100 : 0);
        }

        setFragmentAdapter(fragment, newAdapter);
        setFragmentSongInfoPtr(fragment, newSongPtr);
        MERGED_BY_SONG_PTR.put(newSongPtr, newActive);
        if (oldSongPtr != newSongPtr) {
            LyricsInterludes.setActiveSong(newSongPtr);
            if (oldSongPtr != null) MERGED_BY_SONG_PTR.remove(oldSongPtr);
        }

        clearRecycledViewPool(recycler);
        Class<?> recyclerAdapterCls = Class.forName("androidx.recyclerview.widget.RecyclerView$f");
        Method setAdapter = findMethod(recycler.getClass(), "setAdapter", recyclerAdapterCls);
        if (setAdapter != null) setAdapter.invoke(recycler, newAdapter);

        if (layoutMgr != null && anchorPos >= 0) {
            Method scrollToPosWithOffset = findMethod(layoutMgr.getClass(), "u1", int.class, int.class);
            if (scrollToPosWithOffset != null) {
                scrollToPosWithOffset.invoke(layoutMgr, anchorPos, anchorTopPx);
            }
        }

        if (newAdapter instanceof LyricsBlur.Adapter) {
            LyricsBlur.onRowsChanged((LyricsBlur.Adapter) newAdapter);
        }
        if (refreshClock) triggerProcessEvents(fragment);
    }

    private static Set<Integer> activeLineIds(Object adapter, boolean previous) {
        Set<Integer> result = new LinkedHashSet<>();
        if (lineState(adapter, previous) instanceof Set<?> values) {
            for (Object value : values) {
                if (value instanceof Integer line) result.add(line);
            }
        }
        return result;
    }

    private static Object lineState(Object adapter, boolean previous) {
        return getField(adapter, isWordAdapterClass(adapter.getClass())
                ? previous ? "s" : "r"
                : previous ? "o" : "n");
    }

    @SuppressWarnings("unchecked")
    private static void seedLineIds(Object adapter, Set<Integer> lines, boolean previous) {
        if (lineState(adapter, previous) instanceof Set<?> state) {
            ((Set<Integer>) state).addAll(lines);
        }
    }

    private static void copyRendererFlags(Object oldAdapter, Object newAdapter) throws Exception {
        for (String field : new String[]{"d", "e", "f"}) {
            Object value = getField(oldAdapter, field);
            Field target = findDeclaredField(newAdapter.getClass(), field);
            if (target != null && value instanceof Boolean) target.set(newAdapter, value);
        }
        boolean word = isWordAdapterClass(oldAdapter.getClass());
        callOneArg(newAdapter, "P", boolean.class, Boolean.TRUE.equals(getField(oldAdapter, word ? "A" : "s")));
        callOneArg(newAdapter, "Q", boolean.class, Boolean.TRUE.equals(callNoArgs(oldAdapter, "C")));
    }

    private static void clearRecycledViewPool(ViewGroup recycler) {
        try {
            Object pool = callNoArgs(recycler, "getRecycledViewPool");
            if (pool == null) return;
            Method clear = findMethod(pool.getClass(), "a");
            if (clear != null) clear.invoke(pool);
        } catch (Throwable ignored) {
        }
    }

    private static void applyMergedToAdapter(
            Object fragment,
            ViewGroup recycler,
            Object adapter,
            FragmentSession session,
            Object newSongPtr,
            ActiveMerged newActive) throws Exception {
        Object oldSongPtr = getFragmentSongInfoPtr(fragment);
        ActiveMerged oldActive = oldSongPtr != null ? MERGED_BY_SONG_PTR.get(oldSongPtr) : null;

        Object desiredAdapter = selectAdapterForSegment(fragment, newActive, adapter);
        if (desiredAdapter != null && desiredAdapter != adapter) {
            switchAdapterForMerged(
                    fragment, recycler, adapter, desiredAdapter, newSongPtr, newActive, true);
            return;
        }

        int oldInterlude = getAdapterInterludeIndex(adapter);

        if (oldActive == null) {
            // Adapter currently holds a native/unmerged SongInfoPtr. Use the adapter's own setter so
            // n8c, writers, duet map, timing flags and active state reset cleanly.
            setFragmentSongInfoPtr(fragment, newSongPtr);
            MERGED_BY_SONG_PTR.put(newSongPtr, newActive);
            LyricsInterludes.setActiveSong(newSongPtr);
            callOneArg(adapter, "R", getSongInfoPtrClass(), newSongPtr);
            if (adapter instanceof LyricsBlur.Adapter) {
                LyricsBlur.onRowsChanged((LyricsBlur.Adapter) adapter);
            }
            triggerProcessEvents(fragment);
            return;
        }

        int newDots = oldInterlude < 0 ? -1 : remapLine(oldActive, newActive, oldInterlude);
        List<Long> oldRows = rowKeys(oldActive, oldInterlude);
        List<Long> newRows = rowKeys(newActive, newDots);
        ContinuousLyricsPolicy.RowOverlap overlap = ContinuousLyricsPolicy.sharedRows(oldRows, newRows);
        boolean reindexed = !sameLineIndices(oldActive, newActive);
        boolean structural = !oldRows.equals(newRows);
        View anchor = null;
        int anchorPosition = -1;
        int anchorTop = 0;
        Object layoutManager = getFragmentLayoutManager(fragment);
        if (structural && overlap.count > 0 && layoutManager != null) {
            int first = asInt(callNoArgs(layoutManager, "e1"), -1);
            if (first >= overlap.oldStart && first < overlap.oldStart + overlap.count) {
                Method findChild = findMethod(layoutManager.getClass(), "F", int.class);
                Object view = findChild == null ? null : findChild.invoke(layoutManager, first);
                if (view instanceof View child) {
                    anchor = child;
                    anchorPosition = overlap.newStart + first - overlap.oldStart;
                    Object orientation = getField(layoutManager, "N");
                    Method decoratedStart = orientation == null ? null
                            : findMethod(orientation.getClass(), "b", View.class);
                    int top = decoratedStart == null ? child.getTop()
                            : asInt(decoratedStart.invoke(orientation, child), child.getTop());
                    anchorTop = top - recycler.getPaddingTop();
                }
            }
        }

        // Install the data before notifying RecyclerView. Its callbacks read the new counts.
        setFragmentSongInfoPtr(fragment, newSongPtr);
        MERGED_BY_SONG_PTR.put(newSongPtr, newActive);
        LyricsInterludes.setActiveSong(newSongPtr);
        updateAdapterFields(adapter, newSongPtr, newActive.layout);
        if (reindexed || newDots != oldInterlude) {
            reindexNativeState(fragment, adapter, oldActive, newActive, oldInterlude, newDots);
        }
        setAdapterInterludeIndex(adapter, newDots);

        int oldEnd = overlap.oldStart + overlap.count;
        int newEnd = overlap.newStart + overlap.count;
        if (oldEnd < oldRows.size()) notifyAdapterRemoved(adapter, oldEnd, oldRows.size() - oldEnd);
        if (overlap.oldStart > 0) notifyAdapterRemoved(adapter, 0, overlap.oldStart);
        if (overlap.newStart > 0) notifyAdapterInserted(adapter, 0, overlap.newStart);
        if (newEnd < newRows.size()) notifyAdapterInserted(adapter, newEnd, newRows.size() - newEnd);
        for (int i = 0; i < overlap.count; i++) {
            if (rowContentChanged(oldActive, newActive,
                    oldRows.get(overlap.oldStart + i), reindexed)) {
                notifyAdapterChanged(adapter, overlap.newStart + i, 1);
            }
        }

        if (anchor != null && anchor.getParent() == recycler
                && overlap.oldStart != overlap.newStart
                && asInt(callNoArgs(recycler, "getScrollState"), 0) == 0) {
            Method scroll = findMethod(layoutManager.getClass(), "u1", int.class, int.class);
            if (scroll != null) scroll.invoke(layoutManager, anchorPosition, anchorTop);
        }
        if (structural && adapter instanceof LyricsBlur.Adapter) {
            LyricsBlur.onRowsChanged((LyricsBlur.Adapter) adapter);
        }
        triggerProcessEvents(fragment);
    }

    private static final long DOTS_KEY = -2L;

    private static List<Long> rowKeys(ActiveMerged active, int dots) {
        List<Long> keys = new ArrayList<>(active.layout.totalLineCount + 2);
        for (int i = 0; i <= active.layout.totalLineCount; i++) {
            if (i == dots) keys.add(DOTS_KEY);
            var span = active.layout.findSegmentForLine(i);
            int index = span == null ? active.tracks.size() - 1 : active.layout.segments.indexOf(span);
            long row = span == null || i == span.footerLineIndex ? 0xffffffffL : i - span.firstLineIndex;
            keys.add((active.tracks.get(index).occurrence << 32) | row);
        }
        return keys;
    }

    private static int trackIndex(ActiveMerged active, long occurrence) {
        for (int i = 0; i < active.tracks.size(); i++) {
            if (active.tracks.get(i).occurrence == occurrence) return i;
        }
        return -1;
    }

    private static boolean rowContentChanged(ActiveMerged old, ActiveMerged next, long row, boolean reindexed) {
        if (row == DOTS_KEY) return false;
        int i = trackIndex(old, row >>> 32);
        int j = trackIndex(next, row >>> 32);
        if (i < 0 || j < 0) return true;
        if ((row & 0xffffffffL) == 0xffffffffL) {
            var before = old.layout.segments.get(i);
            var after = next.layout.segments.get(j);
            return (before.footerLineIndex < 0) != (after.footerLineIndex < 0)
                    || !before.writersText.equals(after.writersText);
        }
        return old.layout.wordTiming != next.layout.wordTiming
                || !old.tracks.get(i).ttml.equals(next.tracks.get(j).ttml)
                || (reindexed && old.layout.segments.get(i).firstLineIndex
                        != next.layout.segments.get(j).firstLineIndex);
    }

    private static boolean sameLineIndices(ActiveMerged old, ActiveMerged next) {
        for (int i = 0; i < old.tracks.size(); i++) {
            int j = trackIndex(next, old.tracks.get(i).occurrence);
            if (j < 0 || old.layout.segments.get(i).firstLineIndex
                    != next.layout.segments.get(j).firstLineIndex) return false;
        }
        return true;
    }

    private static int remapLine(ActiveMerged old, ActiveMerged next, int line) {
        var before = old.layout.findSegmentForLine(line);
        if (before == null) return -1;
        int i = old.layout.segments.indexOf(before);
        int j = trackIndex(next, old.tracks.get(i).occurrence);
        if (j < 0) return -1;
        var after = next.layout.segments.get(j);
        if (line == before.footerLineIndex) return after.footerLineIndex;
        int mapped = after.firstLineIndex + line - before.firstLineIndex;
        return mapped <= after.lastLineIndex ? mapped : -1;
    }
    // -------------------------------------------------------------------------
    // TTML fetching (offline file + online MediaAPI coroutine bridge)
    // -------------------------------------------------------------------------

    private static String fetchTrackTtml(TrackInfo track, String[] langs, String[] scripts) {
        if (track.offlinePath != null && !track.offlinePath.isEmpty()) {
            String offline = tryReadOfflineTtml(track.offlinePath);
            if (offline != null && !offline.trim().isEmpty()) {
                return offline;
            }
        }
        return fetchOnlineTtml(track.adamId, langs, scripts);
    }

    private static String tryReadOfflineTtml(String path) {
        try {
            File file = new File(path);
            if (!file.exists() || !file.isFile() || file.length() > 2_000_000L) return null;
            byte[] bytes;
            try (FileInputStream in = new FileInputStream(file);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                }
                bytes = out.toByteArray();
            }
            String text = new String(bytes, StandardCharsets.UTF_8).trim();
            if (text.startsWith("<")) {
                return text;
            }
            if (text.startsWith("{")) {
                JSONObject obj = new JSONObject(text);
                JSONObject attrs = obj.optJSONObject("attributes");
                if (attrs != null) {
                    String loc = attrs.optString("ttmlLocalizations", "");
                    if (!loc.isEmpty()) return loc;
                    String plain = attrs.optString("ttml", "");
                    if (!plain.isEmpty()) return plain;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String fetchOnlineTtml(long adamId, String[] langs, String[] scripts) {
        try {
            Class<?> contClass = cachedContinuationClass;
            if (contClass == null) {
                contClass = Class.forName("kotlin.coroutines.Continuation");
                cachedContinuationClass = contClass;
            }
            Object emptyCtx = getEmptyCoroutineContext(contClass);
            if (emptyCtx == null) return null;

            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<Object> asyncResult = new AtomicReference<>();

            Object continuation = Proxy.newProxyInstance(
                    contClass.getClassLoader(),
                    new Class<?>[]{contClass},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("getContext".equals(name)) {
                            return emptyCtx;
                        }
                        if ("resumeWith".equals(name)) {
                            if (args != null && args.length > 0) {
                                asyncResult.set(args[0]);
                            }
                            latch.countDown();
                            return null;
                        }
                        if ("toString".equals(name)) return "ContinuousLyricsContinuation";
                        if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                        if ("equals".equals(name)) return args != null && args.length == 1 && args[0] == proxy;
                        return null;
                    });

            Object immediate = fetchLyricsApi(String.valueOf(adamId), langs, scripts, continuation);
            Object response;
            if (immediate != null && isCoroutineSuspended(immediate)) {
                if (!latch.await(PREFETCH_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    return null;
                }
                response = unwrapKotlinResult(asyncResult.get());
            } else {
                response = immediate;
            }
            return extractTtmlFromMediaApiResponse(response);
        } catch (Throwable t) {
            Log.w(TAG, "fetchOnlineTtml failed for adamId=" + adamId, t);
            return null;
        }
    }

    private static Object getEmptyCoroutineContext(Class<?> contClass) {
        if (cachedEmptyCoroutineContext != null) return cachedEmptyCoroutineContext;
        try {
            Method getContext = contClass.getMethod("getContext");
            Class<?> ctxIface = getContext.getReturnType();
            if (!ctxIface.isInterface()) return null;

            Object proxy = Proxy.newProxyInstance(
                    ctxIface.getClassLoader(),
                    new Class<?>[]{ctxIface},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object p, Method m, Object[] args) {
                            String name = m.getName();
                            if ("get".equals(name)) return null;
                            if ("fold".equals(name) && args != null && args.length >= 1) return args[0];
                            if ("plus".equals(name) && args != null && args.length >= 1) return args[0];
                            if ("minusKey".equals(name)) return p;
                            if ("hashCode".equals(name)) return 0;
                            if ("equals".equals(name)) return args != null && args.length == 1 && args[0] == p;
                            if ("toString".equals(name)) return "EmptyCoroutineContext";
                            return null;
                        }
                    });
            cachedEmptyCoroutineContext = proxy;
            return proxy;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isCoroutineSuspended(Object obj) {
        if (obj == null) return false;
        String s = String.valueOf(obj);
        return "COROUTINE_SUSPENDED".equals(s);
    }

    private static Object unwrapKotlinResult(Object value) {
        if (value == null) return null;
        String name = value.getClass().getName();
        if (name.endsWith("Result$Failure")) {
            return null;
        }
        return value;
    }

    private static String extractTtmlFromMediaApiResponse(Object response) {
        if (response == null) return null;
        try {
            Object dataObj = callNoArgs(response, "getData");
            if (!(dataObj instanceof Object[])) return null;
            Object[] data = (Object[]) dataObj;
            if (data.length == 0 || data[0] == null) return null;
            Object attrs = callNoArgs(data[0], "getAttributes");
            if (attrs == null) return null;
            String loc = asString(callNoArgs(attrs, "getTtmlLocalizations"));
            if (!loc.isEmpty()) return loc;
            String plain = asString(callNoArgs(attrs, "getTtml"));
            return plain.isEmpty() ? null : plain;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // Timeline & metadata helpers
    // -------------------------------------------------------------------------

    private static int computeNextIndex(int curIdx, int windowCount, int repeatMode) {
        if (curIdx < 0 || windowCount <= 0) return -1;
        if (repeatMode == 1) return -1; // repeat-one restarts the same track; never merge it as next
        int next = curIdx + 1;
        if (next < windowCount) return next;
        return repeatMode == 2 && windowCount > 1 ? 0 : -1; // repeat-all wraps around
    }

    private static TrackInfo readTimelineTrack(Object timeline, int index) {
        if (timeline == null || index < 0) return null;
        try {
            int count = asInt(callNoArgs(timeline, "o"), 0);
            if (index >= count) return null;

            Class<?> windowClass = Class.forName(timeline.getClass().getSuperclass() != null
                    && !timeline.getClass().getName().contains("$")
                    ? timeline.getClass().getName() + "$d"
                    : findTimelineWindowClassName(timeline.getClass()));
            Object window = windowClass.getDeclaredConstructor().newInstance();
            Method getWindow = findMethod(timeline.getClass(), "m", int.class, windowClass, long.class);
            if (getWindow == null) return null;
            getWindow.invoke(timeline, index, window, 0L);

            Object mediaItem = getField(window, "c");
            if (mediaItem == null) return null;
            long durationUs = asLong(getField(window, "n"), 0L);
            long winDurMs = (durationUs > 0L && durationUs < 86_400_000_000L) ? durationUs / 1000L : 0L;

            String mediaIdStr = asString(getField(mediaItem, "a"));
            Object metadata = getField(mediaItem, "d");
            long metaDurMs = coerceLong(getField(metadata, "h"), 0L);
            Bundle extras = metadata != null ? (Bundle) getField(metadata, "K") : null;

            long adamId = -1L;
            long queueId = 0L;
            boolean hasLyrics = true;
            String offlinePath = null;
            long extraDurMs = 0L;
            if (extras != null) {
                adamId = coerceLong(extras.get(META_MEDIA_ID), -1L);
                queueId = coerceLong(extras.get(META_ITEM_QUEUE_ID), 0L);
                Boolean hl = coerceBoolean(extras.get(META_HAS_LYRICS));
                if (hl != null) hasLyrics = hl;
                Object offlineObj = extras.get(META_OFFLINE_LYRICS_PATH);
                offlinePath = offlineObj != null ? asString(offlineObj) : null;
                long androidDur = coerceLong(extras.get(META_ANDROID_DURATION), 0L);
                long appleDur = coerceLong(extras.get(META_DURATION), 0L);
                extraDurMs = androidDur > 0L ? androidDur : appleDur;
            }
            if (adamId <= 0L) {
                adamId = parseLongSafe(mediaIdStr, -1L);
            }
            // uxf.m() leaves mkl$d.n at 0 for queue windows; sad.h (MediaMetadata.durationMs) is authoritative.
            long durationMs = metaDurMs > 0L ? metaDurMs
                    : winDurMs > 0L ? winDurMs
                    : extraDurMs;
            return new TrackInfo(
                    adamId, queueId, index, durationMs, null, "", null, hasLyrics, offlinePath);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static long coerceLong(Object obj, long fallback) {
        if (obj instanceof Number) return ((Number) obj).longValue();
        if (obj instanceof Boolean) return ((Boolean) obj) ? 1L : 0L;
        if (obj instanceof String) {
            String s = ((String) obj).trim();
            if (s.isEmpty()) return fallback;
            long v = parseLongSafe(s, Long.MIN_VALUE);
            return v == Long.MIN_VALUE ? fallback : v;
        }
        return fallback;
    }

    private static Boolean coerceBoolean(Object obj) {
        if (obj instanceof Boolean) return (Boolean) obj;
        if (obj instanceof Number) return ((Number) obj).intValue() != 0;
        if (obj instanceof String) {
            String s = ((String) obj).trim();
            if ("true".equalsIgnoreCase(s) || "1".equals(s)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(s) || "0".equals(s)) return Boolean.FALSE;
        }
        return null;
    }

    private static long readMediaBrowserDurationMs(Object mediaBrowser) {
        if (mediaBrowser == null) return 0L;
        try {
            Object mediaItem = callNoArgs(mediaBrowser, "m");
            if (mediaItem == null) return 0L;
            Object metadata = getField(mediaItem, "d");
            long d = coerceLong(getField(metadata, "h"), 0L);
            if (d > 0L) return d;
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static long readPlayerDurationMs(Object mediaBrowser, long referenceMs) {
        if (mediaBrowser == null) return 0L;
        long d = coerceLong(callNoArgs(mediaBrowser, "getDuration"), 0L);
        if (d <= 0L || d > 86_400_000L) return 0L;
        if (referenceMs > 0L) {
            long tolerance = Math.max(2_000L, referenceMs / 50L);
            if (Math.abs(d - referenceMs) > tolerance) return 0L;
        }
        return d;
    }

    private static long readPlaybackItemDurationMs(Object fragment) {
        try {
            Object item = getFragmentPlaybackItem(fragment);
            if (item == null) return 0L;
            long d = coerceLong(callNoArgs(item, "getPlaybackDuration"), 0L);
            if (d > 0L) {
                // PlaybackItem.getPlaybackDuration() is in seconds on this app.
                return d < 100_000L ? d * 1000L : d;
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static long readNativeSongDurationMs(Object songInfoPtr) {
        try {
            Object nativeSong = callNoArgs(songInfoPtr, "get");
            long d = coerceLong(callNoArgs(nativeSong, "getDuration"), 0L);
            if (d > 0L) return d;
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    private static void invalidateSession(Object fragment) {
        FragmentSession session = SESSIONS.get(fragment);
        if (session == null) return;
        session.prefetchToken++;
        session.pendingNext = null;
        session.mergeGeneration++;
        session.pendingLayout = null;
        session.holdRendererFor = null;
        session.pendingRenderer = null;
        session.prevTrack = null;
        session.curTrack = null;
        session.nextTrack = null;
    }

    private static void triggerProcessEvents(Object fragment) {
        if (fragment == null) return;
        try {
            Context ctx = LrclibController.getAppContext();
            if (ctx != null && cachedFragmentHandlerField != null) {
                int msgId = LrclibStrings.id(ctx, "id", "message_lyrics_process_events");
                Object handlerObj = cachedFragmentHandlerField.get(fragment);
                if (msgId != 0 && handlerObj instanceof Handler) {
                    ((Handler) handlerObj).removeMessages(msgId);
                }
            }
            Object mediaBrowser = LrclibReflection.getMediaBrowser(fragment);
            if (mediaBrowser != null && cachedFragmentProcessEventsMethod != null) {
                int playbackState = asInt(callNoArgs(mediaBrowser, "getPlaybackState"), 3);
                cachedFragmentProcessEventsMethod.invoke(fragment, playbackState);
            }
        } catch (Throwable t) {
            Log.w(TAG, "triggerProcessEvents failed", t);
        }
    }

    private static String findTimelineWindowClassName(Class<?> timelineCls) {
        for (Class<?> cur = timelineCls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Method m : cur.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("m".equals(m.getName()) && p.length == 3 && p[0] == int.class && p[2] == long.class) {
                    return p[1].getName();
                }
            }
        }
        return "mkl$d";
    }
    private static long readWindowDurationMs(Object timeline, int index, int windowCount) {
        if (timeline == null || index < 0 || index >= windowCount) return 0L;
        TrackInfo info = readTimelineTrack(timeline, index);
        return info != null ? info.durationMs : 0L;
    }

    private static Set<Long> extractPlayerMediaItemIds(Object playerMediaItem) {
        Set<Long> ids = new LinkedHashSet<>();
        if (playerMediaItem == null) return ids;
        long reporting = asLong(callNoArgs(playerMediaItem, "getReportingAdamId"), -1L);
        if (reporting > 0L) ids.add(reporting);
        long playbackStore = parseLongSafe(asString(callNoArgs(playerMediaItem, "getPlaybackStoreId")), -1L);
        if (playbackStore > 0L) ids.add(playbackStore);
        long subscriptionStore = parseLongSafe(
                asString(callNoArgs(playerMediaItem, "getSubscriptionStoreId")), -1L);
        if (subscriptionStore > 0L) ids.add(subscriptionStore);
        return ids;
    }

    private static Long lookupCrossfadeOffset(TrackInfo lead, TrackInfo follow) {
        if (lead == null || follow == null) return null;
        Long direct = CROSSFADE_OFFSETS.get(lead.adamId + ":" + follow.adamId);
        if (direct != null) return direct;
        synchronized (CROSSFADE_PLANS) {
            for (CrossfadePlan plan : CROSSFADE_PLANS) {
                if (plan.leadIds.contains(lead.adamId) && plan.followIds.contains(follow.adamId)) {
                    return plan.offsetMs;
                }
            }
        }
        return null;
    }

    private static String[] buildSystemLyricsLanguages(Object fragment) {
        try {
            Object vm = LrclibReflection.getLyricsViewModelFromFragment(fragment);
            String lang = vm != null ? asString(callNoArgs(vm, "getCurrentSystemLyricsLanguage")) : "";
            if (lang.isEmpty()) {
                Class<?> localeUtil = Class.forName("com.apple.android.music.playback.util.LocaleUtil");
                lang = asString(localeUtil.getMethod("getSystemLyricsLanguage").invoke(null));
            }
            return new String[]{lang};
        } catch (Throwable ignored) {
            return new String[]{Locale.getDefault().toLanguageTag()};
        }
    }

    @SuppressWarnings("unchecked")
    private static String[] buildSystemLyricsScripts() {
        try {
            Class<?> localeUtil = Class.forName("com.apple.android.music.playback.util.LocaleUtil");
            Object listObj = localeUtil.getMethod("getSystemLyricsScripts").invoke(null);
            if (listObj instanceof List) {
                List<String> list = (List<String>) listObj;
                String lang = Locale.getDefault().getLanguage();
                String[] out = new String[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    out[i] = lang + "-" + list.get(i);
                }
                return out;
            }
        } catch (Throwable ignored) {
        }
        return new String[0];
    }

    // -------------------------------------------------------------------------
    // Adapter field updates & line-set shifting
    // -------------------------------------------------------------------------

    private static void updateAdapterFields(
            Object adapter,
            Object newSongPtr,
            ContinuousLyricsPolicy.MergedLyrics layout) throws Exception {
        Class<?> cls = adapter.getClass();
        Object nativeSong = callNoArgs(newSongPtr, "get");
        if (nativeSong == null) return;

        // 1. Update SongInfoPtr field (o in kka, l in fvf)
        Field songField = findFieldByType(cls, getSongInfoPtrClass());
        if (songField != null) {
            songField.set(adapter, newSongPtr);
        }

        // 2. Update n8c field (p in kka, m in fvf)
        Object sections = callNoArgs(nativeSong, "getSections");
        Field n8cField = findN8cField(cls);
        if (n8cField != null && sections != null) {
            Constructor<?> ctor = n8cField.getType().getDeclaredConstructor(sections.getClass());
            ctor.setAccessible(true);
            n8cField.set(adapter, ctor.newInstance(sections));
        }

        // 3. Update writers CharSequence field (K in kka, z in fvf)
        Field writersField = findFieldByType(cls, CharSequence.class);
        if (writersField != null) {
            CharSequence formatted = formatNativeWriters(newSongPtr);
            if (formatted == null) {
                Context ctx = LrclibController.getAppContext();
                formatted = formatInterSongWriters(ctx, layout.bottomWritersText);
            }
            writersField.set(adapter, formatted);
        }

        // 4. Update kka word-timing / person-agent flags (c0, e0); absent on fvf.
        Field c0Field = findDeclaredField(cls, "c0");
        if (c0Field != null && c0Field.getType() == boolean.class) {
            c0Field.setBoolean(adapter, layout.wordTiming);
        }
        Field e0Field = findDeclaredField(cls, "e0");
        if (e0Field != null && e0Field.getType() == int.class) {
            e0Field.setInt(adapter, countPersonAgents(nativeSong));
        }


    }

    private static int countPersonAgents(Object nativeSong) {
        try {
            Object agents = callNoArgs(nativeSong, "getAgents");
            if (agents == null) return 0;
            long size = asLong(callNoArgs(agents, "size"), 0L);
            int count = 0;
            for (long i = 0; i < size; i++) {
                Object ptr = callOneArg(agents, "get", long.class, i);
                Object agent = callNoArgs(ptr, "get");
                Object type = callNoArgs(agent, "getType");
                if (type != null && "Person".equals(String.valueOf(type))) count++;
            }
            return count;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void reindexNativeState(Object fragment, Object adapter, ActiveMerged old,
            ActiveMerged next, int oldDots, int newDots) throws Exception {
        boolean word = isWordAdapterClass(adapter.getClass());
        for (String name : word ? new String[]{"q", "r", "s"} : new String[]{"n", "o"}) {
            remapSet(getField(adapter, name), old, next);
        }
        if (word) {
            for (String name : new String[]{"w", "x"}) remapSparse(getField(adapter, name), old, next);
            Integer oldSelection = (Integer) getField(adapter, "u");
            if (oldSelection != null) {
                int mapped = remapLine(old, next, oldSelection);
                findDeclaredField(adapter.getClass(), "u").set(adapter, mapped < 0 ? null : mapped);
                if (mapped < 0 && getField(adapter, "t") instanceof Set<?> words) words.clear();
            }
        }
        remapSet(getField(fragment, "B0"), old, next);
        remapSparse(getField(fragment, "C0"), old, next);
        remapSparse(getField(fragment, "D0"), old, next);
        Object heights = getField(fragment, "E0");
        if (heights instanceof android.util.SparseIntArray array) {
            android.util.SparseIntArray previous = array.clone();
            array.clear();
            for (int i = 0; i < previous.size(); i++) {
                int line = remapLine(old, next, previous.keyAt(i));
                if (line >= 0) array.put(line, previous.valueAt(i));
            }
        }
        for (String name : new String[]{"z0", "A0"}) {
            remapPosition(fragment, name, old, next, oldDots, newDots);
        }
        Object animator = getField(fragment, "k0");
        if (animator != null) remapPosition(animator, "t", old, next, oldDots, newDots);
    }

    private static void remapPosition(Object target, String name, ActiveMerged old,
            ActiveMerged next, int oldDots, int newDots) throws Exception {
        Field field = findDeclaredField(target.getClass(), name);
        if (field == null || field.getType() != int.class) return;
        int position = field.getInt(target);
        if (position < 0) return;
        if (position == oldDots) {
            field.setInt(target, newDots);
            return;
        }
        int line = remapLine(old, next, oldDots >= 0 && position > oldDots ? position - 1 : position);
        field.setInt(target, newDots >= 0 && line >= newDots ? line + 1 : line);
    }

    @SuppressWarnings("unchecked")
    private static void remapSet(Object value, ActiveMerged old, ActiveMerged next) {
        if (!(value instanceof java.util.Collection<?> raw) || raw.isEmpty()) return;
        java.util.Collection<Integer> set = (java.util.Collection<Integer>) raw;
        List<Integer> saved = new ArrayList<>(set);
        set.clear();
        for (int line : saved) {
            int mapped = remapLine(old, next, line);
            if (mapped >= 0) set.add(mapped);
        }
    }

    @SuppressWarnings("unchecked")
    private static void remapSparse(Object value, ActiveMerged old, ActiveMerged next) {
        if (!(value instanceof SparseArray<?> raw)) return;
        SparseArray<Object> rows = (SparseArray<Object>) raw;
        SparseArray<Object> saved = rows.clone();
        rows.clear();
        for (int i = 0; i < saved.size(); i++) {
            int mapped = remapLine(old, next, saved.keyAt(i));
            if (mapped >= 0) rows.put(mapped, saved.valueAt(i));
        }
    }
    private static final class AlignmentProfile {
        final SparseArray<Object> rows;
        final int personCount;

        AlignmentProfile(SparseArray<Object> rows, int personCount) {
            this.rows = rows;
            this.personCount = personCount;
        }
    }

    private static final ThreadLocal<AlignmentProfile> ALIGNMENT_SCOPE = new ThreadLocal<>();

    public static Object enterAlignment(Object adapter, int line, boolean adapterPosition) {
        AlignmentProfile previous = ALIGNMENT_SCOPE.get();
        ActiveMerged active = MERGED_BY_SONG_PTR.get(getAdapterSongInfoPtr(adapter));
        if (active == null || active.alignment == null) {
            ALIGNMENT_SCOPE.remove();
        } else {
            int dots = getAdapterInterludeIndex(adapter);
            if (adapterPosition && dots >= 0 && line >= dots) line--;
            AlignmentProfile profile = active.alignment.get(line);
            if (profile == null) ALIGNMENT_SCOPE.remove();
            else ALIGNMENT_SCOPE.set(profile);
        }
        return previous;
    }

    public static void leaveAlignment(Object previous) {
        if (previous == null) ALIGNMENT_SCOPE.remove();
        else ALIGNMENT_SCOPE.set((AlignmentProfile) previous);
    }

    public static SparseArray<?> scopedDuetRows(SparseArray<?> fallback) {
        AlignmentProfile profile = ALIGNMENT_SCOPE.get();
        return profile == null ? fallback : profile.rows;
    }

    public static int scopedPersonCount(int fallback) {
        AlignmentProfile profile = ALIGNMENT_SCOPE.get();
        return profile == null ? fallback : profile.personCount;
    }

    private static final class SourceAlignment {
        final List<String> texts;
        final List<String> agents;
        final List<Object> types;
        final int[] sides;
        final boolean duet;
        final int personCount;

        SourceAlignment(List<String> texts, List<String> agents, List<Object> types,
                int[] sides, boolean duet, int personCount) {
            this.texts = texts;
            this.agents = agents;
            this.types = types;
            this.sides = sides;
            this.duet = duet;
            this.personCount = personCount;
        }
    }

    private static final Map<List<String>, SourceAlignment> SOURCE_ALIGNMENT =
            new LinkedHashMap<List<String>, SourceAlignment>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<List<String>, SourceAlignment> eldest) {
                    return size() > MAX_TTML_CACHE_ENTRIES;
                }
            };

    private static SourceAlignment sourceAlignment(TrackInfo track, Constructor<?> sectionsCtor) throws Exception {
        List<String> key = java.util.Arrays.asList(track.ttml, track.script);
        SourceAlignment cached = SOURCE_ALIGNMENT.get(key);
        if (cached != null) return cached;
        Object ptr = LrclibReflection.parseTtmlToSongInfoPtr(
                track.ttml, track.adamId, track.queueId, track.lyricsId, track.script);
        Object song = callNoArgs(ptr, "get");
        Object sections = sectionsCtor.newInstance(callNoArgs(song, "getSections"));
        int count = asInt(callNoArgs(sections, "b"), 0);
        int persons = countPersonAgents(song);
        int others = 0;
        Object agents = callNoArgs(song, "getAgents");
        long agentCount = asLong(callNoArgs(agents, "size"), 0L);
        for (long i = 0; i < agentCount; i++) {
            Object agent = callNoArgs(callOneArg(agents, "get", long.class, i), "get");
            if ("Other".equals(asString(callNoArgs(agent, "getType")))) others++;
        }
        Method isRtl = findMethod(Class.forName("llk"), "a", String.class);
        List<String> texts = new ArrayList<>(count);
        List<String> ids = new ArrayList<>(count);
        List<Object> types = new ArrayList<>(count);
        List<ContinuousLyricsPolicy.SingerLine> lines = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Object line = getNativeLine(sections, i);
            String id = asString(callNoArgs(line, "getAgent"));
            String html = asString(callNoArgs(line, "getHtmlLineText"));
            Object agent = id.isEmpty() ? null : callNoArgs(callOneArg(song, "getAgent", String.class, id), "get");
            Object type = callNoArgs(agent, "getType");
            ids.add(id);
            texts.add(visibleText(html));
            types.add(type);
            lines.add(new ContinuousLyricsPolicy.SingerLine(id, asString(type),
                    Boolean.TRUE.equals(isRtl.invoke(null, html))));
        }
        int[] sides = ContinuousLyricsPolicy.standaloneAlignment(lines);
        boolean duet = false;
        if (persons + others > 1) {
            for (int side : sides) duet |= side == 6;
        }
        SourceAlignment result = new SourceAlignment(texts, ids, types, sides, duet, persons);
        SOURCE_ALIGNMENT.put(key, result);
        return result;
    }

    private static String visibleText(String html) {
        return Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY).toString().replace('\u00a0', ' ').trim();
    }

    private static Object getNativeLine(Object sections, int index) throws Exception {
        return callNoArgs(callOneArg(sections, "a", int.class, index), "get");
    }

    private static boolean prepareAlignment(Object ptr, ActiveMerged active, Object adapter) throws Exception {
        Object song = callNoArgs(ptr, "get");
        Object sections = callNoArgs(song, "getSections");
        if (sections == null) return false;
        Field field = findN8cField(adapter.getClass());
        if (field == null) return false;
        Constructor<?> sectionsCtor = field.getType().getDeclaredConstructor(sections.getClass());
        sectionsCtor.setAccessible(true);
        Object flattened = sectionsCtor.newInstance(sections);
        if (asInt(callNoArgs(flattened, "b"), -1) != active.layout.totalLineCount) return false;

        Constructor<?> row = Class.forName("com.apple.android.music.player.viewmodel.PlayerLyricsViewModel$a")
                .getDeclaredConstructors()[0];
        row.setAccessible(true);
        SparseArray<AlignmentProfile> byLine = new SparseArray<>();
        for (int i = 0; i < active.tracks.size(); i++) {
            var span = active.layout.segments.get(i);
            SourceAlignment source = sourceAlignment(active.tracks.get(i), sectionsCtor);
            if (source.texts.size() != span.lastLineIndex - span.firstLineIndex + 1) return false;
            SparseArray<Object> rows = source.duet ? new SparseArray<>() : null;
            AlignmentProfile profile = new AlignmentProfile(rows, source.personCount);
            for (int line = span.firstLineIndex; line <= span.lastLineIndex; line++) {
                int local = line - span.firstLineIndex;
                Object nativeLine = getNativeLine(flattened, line);
                int id = asInt(callNoArgs(nativeLine, "getLineId"), -1);
                if (id != line || !source.texts.get(local).equals(
                        visibleText(asString(callNoArgs(nativeLine, "getHtmlLineText"))))) return false;
                if (rows != null) {
                    rows.put(id, row.newInstance(source.agents.get(local), source.types.get(local), source.sides[local]));
                }
                byLine.put(line, profile);
            }
            if (span.footerLineIndex >= 0) {
                Object footer = getNativeLine(flattened, span.footerLineIndex);
                if (asInt(callNoArgs(footer, "getLineId"), -1) != span.footerLineIndex
                        || !visibleText(asString(callNoArgs(footer, "getHtmlLineText"))).isEmpty()) return false;
                byLine.put(span.footerLineIndex, new AlignmentProfile(null, 0));
            }
        }
        active.alignment = byLine;
        return true;
    }
    // -------------------------------------------------------------------------
    // Writers formatting & View helpers
    // -------------------------------------------------------------------------

    private static CharSequence formatInterSongWriters(Context context, String writersText) {
        if (writersText == null || writersText.trim().isEmpty()) return "";
        String raw = writersText.trim();
        if (raw.startsWith("Written by:")) {
            raw = raw.substring("Written by:".length()).trim();
        }
        if (raw.isEmpty()) return "";

        String html;
        if (context != null) {
            int prefixId = LrclibStrings.id(context, "string", "writers_credits_prefix");
            if (prefixId != 0) {
                String prefix = context.getString(prefixId);
                if (prefix.contains("%s") || prefix.contains("%1$s")) {
                    html = context.getString(prefixId, raw);
                } else {
                    html = prefix + " " + raw;
                }
            } else {
                html = "Written by: " + raw;
            }
        } else {
            html = "Written by: " + raw;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY);
        }
        //noinspection deprecation
        return Html.fromHtml(html);
    }

    private static int dpToPx(View view, int dp) {
        float density = view.getResources().getDisplayMetrics().density;
        return Math.round(dp * density);
    }

    private static View getBindingRootView(Object viewDataBinding) {
        Object v = getField(viewDataBinding, "d");
        if (v instanceof View) return (View) v;
        Object root = callNoArgs(viewDataBinding, "getRoot");
        return root instanceof View ? (View) root : null;
    }

    // -------------------------------------------------------------------------
    // Fragment / Adapter / hyf reflection helpers
    // -------------------------------------------------------------------------

    private static FragmentSession getOrCreateSession(Object fragment) {
        Object viewModel = LrclibReflection.getLyricsViewModelFromFragment(fragment);
        if (viewModel != null) {
            FRAGMENTS_BY_VIEW_MODEL.put(viewModel, new java.lang.ref.WeakReference<>(fragment));
        }
        synchronized (SESSIONS) {
            FragmentSession s = SESSIONS.get(fragment);
            if (s == null) {
                s = new FragmentSession();
                SESSIONS.put(fragment, s);
            }
            return s;
        }
    }

    private static ContinuousLyricsPolicy.TrackSegmentInput toSegmentInput(
            TrackInfo info, ContinuousLyricsPolicy.SegmentRole role) {
        if (info == null || info.ttml == null || info.ttml.trim().isEmpty()) return null;
        return new ContinuousLyricsPolicy.TrackSegmentInput(
                info.adamId, info.queueId, info.timelineIndex, info.durationMs, info.ttml, null, role);
    }

    private static void ensureFragmentReflection(Object fragment) {
        if (fragmentReflectionInit || fragment == null) return;
        synchronized (ContinuousLyrics.class) {
            if (fragmentReflectionInit) return;
            try {
                Class<?> fragCls = fragment.getClass();
                Class<?> songPtrCls = getSongInfoPtrClass();
                for (Field f : fragCls.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> t = f.getType();
                    if (t == songPtrCls && cachedFragmentSongPtrField == null) {
                        f.setAccessible(true);
                        cachedFragmentSongPtrField = f;
                    } else if (t.getName().equals("androidx.recyclerview.widget.LinearLayoutManager")
                            || (t.getSuperclass() != null
                                    && t.getSuperclass().getName().equals("androidx.recyclerview.widget.LinearLayoutManager"))) {
                        f.setAccessible(true);
                        cachedFragmentLayoutMgrField = f;
                    } else if (cachedFragmentBindingField == null
                            && t.getSuperclass() != null
                            && t.getSuperclass().getName().equals("androidx.databinding.ViewDataBinding")) {
                        f.setAccessible(true);
                        cachedFragmentBindingField = f;
                    } else if (cachedFragmentAdapterField == null && isTimedBaseAdapterType(t)) {
                        f.setAccessible(true);
                        cachedFragmentAdapterField = f;
                    }
                }

                // The fragment owns both timed adapters (line-synced fvf and word-synced kka);
                // g0 is one of them at a time. Cache them so we can swap on timing changes.
                if (cachedTimedBaseClass != null) {
                    for (Field f : fragCls.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        Class<?> t = f.getType();
                        if (t == cachedTimedBaseClass || t.getSuperclass() != cachedTimedBaseClass) continue;
                        f.setAccessible(true);
                        if (isWordAdapterClass(t)) {
                            if (cachedFragmentWordAdapterField == null) cachedFragmentWordAdapterField = f;
                        } else if (cachedFragmentLineAdapterField == null) {
                            cachedFragmentLineAdapterField = f;
                        }
                    }
                }

                // Walk superclass chain for Handler (P) and PlaybackItem (c)
                Class<?> playbackItemCls = Class.forName("com.apple.android.music.model.PlaybackItem");
                for (Class<?> cur = fragCls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
                    if (!cur.getName().startsWith("com.apple.android.music.player.")) continue;
                    for (Field f : cur.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        if (cachedFragmentHandlerField == null && Handler.class.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            cachedFragmentHandlerField = f;
                        } else if (cachedFragmentPlaybackItemField == null && f.getType() == playbackItemCls) {
                            f.setAccessible(true);
                            cachedFragmentPlaybackItemField = f;
                        }
                    }
                }

                // Locate y2(int) -> long on PlayerLyricsViewFragment
                for (Method m : fragCls.getDeclaredMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 1 && p[0] == int.class && m.getReturnType() == long.class) {
                        m.setAccessible(true);
                        cachedFragmentProcessEventsMethod = m;
                        break;
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "ensureFragmentReflection failed", t);
            } finally {
                fragmentReflectionInit = true;
            }
        }
    }

    private static boolean isTimedBaseAdapterType(Class<?> t) {
        if (t == null || !Modifier.isAbstract(t.getModifiers())) return false;
        Class<?> sup = t.getSuperclass();
        if (sup == null || !sup.getName().equals("androidx.recyclerview.widget.RecyclerView$f")) return false;
        // Timed base (gkl) has abstract method R(SongInfoPtr)V
        Class<?> songPtrCls = getSongInfoPtrClass();
        for (Method m : t.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == songPtrCls && m.getReturnType() == void.class) {
                cachedTimedBaseClass = t;
                return true;
            }
        }
        return false;
    }

    private static boolean isWordAdapterClass(Class<?> cls) {
        // kka has the word-timing flag c0; fvf does not.
        Field c0 = findDeclaredField(cls, "c0");
        return c0 != null && c0.getType() == boolean.class;
    }

    private static Object getFragmentWordAdapter(Object fragment) {
        ensureFragmentReflection(fragment);
        try {
            return cachedFragmentWordAdapterField != null ? cachedFragmentWordAdapterField.get(fragment) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getFragmentLineAdapter(Object fragment) {
        ensureFragmentReflection(fragment);
        try {
            return cachedFragmentLineAdapterField != null ? cachedFragmentLineAdapterField.get(fragment) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setFragmentAdapter(Object fragment, Object adapter) throws Exception {
        ensureFragmentReflection(fragment);
        if (cachedFragmentAdapterField != null) {
            cachedFragmentAdapterField.set(fragment, adapter);
        }
    }

    private static Object getFragmentSongInfoPtr(Object fragment) {
        ensureFragmentReflection(fragment);
        try {
            return cachedFragmentSongPtrField != null ? cachedFragmentSongPtrField.get(fragment) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setFragmentSongInfoPtr(Object fragment, Object songPtr) throws Exception {
        ensureFragmentReflection(fragment);
        if (cachedFragmentSongPtrField != null) {
            cachedFragmentSongPtrField.set(fragment, songPtr);
        }
    }

    private static Object getFragmentAdapter(Object fragment) {
        ensureFragmentReflection(fragment);
        try {
            return cachedFragmentAdapterField != null ? cachedFragmentAdapterField.get(fragment) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getFragmentLayoutManager(Object fragment) {
        ensureFragmentReflection(fragment);
        try {
            return cachedFragmentLayoutMgrField != null ? cachedFragmentLayoutMgrField.get(fragment) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getFragmentPlaybackItem(Object fragment) {
        ensureFragmentReflection(fragment);
        try {
            return cachedFragmentPlaybackItemField != null ? cachedFragmentPlaybackItemField.get(fragment) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ViewGroup getFragmentRecyclerView(Object fragment) {
        ensureFragmentReflection(fragment);
        try {
            if (cachedFragmentBindingField == null) return null;
            Object binding = cachedFragmentBindingField.get(fragment);
            if (binding == null) return null;
            if (cachedBindingRecyclerField == null) {
                for (Field f : binding.getClass().getSuperclass() != null
                        ? binding.getClass().getSuperclass().getDeclaredFields()
                        : binding.getClass().getDeclaredFields()) {
                    if (f.getType().getName().equals("androidx.recyclerview.widget.RecyclerView")) {
                        f.setAccessible(true);
                        cachedBindingRecyclerField = f;
                        break;
                    }
                }
                if (cachedBindingRecyclerField == null) {
                    for (Field f : binding.getClass().getDeclaredFields()) {
                        if (f.getType().getName().equals("androidx.recyclerview.widget.RecyclerView")) {
                            f.setAccessible(true);
                            cachedBindingRecyclerField = f;
                            break;
                        }
                    }
                }
            }
            Object rv = cachedBindingRecyclerField != null ? cachedBindingRecyclerField.get(binding) : null;
            return rv instanceof ViewGroup ? (ViewGroup) rv : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object getAdapterSongInfoPtr(Object adapter) {
        try {
            Field f = findFieldByType(adapter.getClass(), getSongInfoPtrClass());
            return f != null ? f.get(adapter) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int getAdapterInterludeIndex(Object adapter) {
        try {
            // kka uses F, fvf uses x
            Field f = findDeclaredField(adapter.getClass(), "F");
            if (f == null || f.getType() != int.class) {
                f = findDeclaredField(adapter.getClass(), "x");
            }
            return (f != null && f.getType() == int.class) ? f.getInt(adapter) : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static void setAdapterInterludeIndex(Object adapter, int value) {
        try {
            Field f = findDeclaredField(adapter.getClass(), "F");
            if (f == null || f.getType() != int.class) {
                f = findDeclaredField(adapter.getClass(), "x");
            }
            if (f != null && f.getType() == int.class) {
                f.setInt(adapter, value);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void invokeHyfSeek(Object hyf, long posMs, boolean autoPlay) throws Exception {
        Method m = findMethod(hyf.getClass(), "G0", long.class, boolean.class);
        if (m != null) {
            m.invoke(hyf, posMs, autoPlay);
        }
    }

    private static Object getPlayerController() {
        try {
            Class<?> ccd = Class.forName("ccd");
            Object singleton = ccd.getMethod("a").invoke(null);
            if (singleton == null) return null;
            Field b = ccd.getDeclaredField("b");
            b.setAccessible(true);
            return b.get(singleton);
        } catch (Throwable t) {
            Log.w(TAG, "getPlayerController failed", t);
            return null;
        }
    }

    private static boolean controllerCrossTrackSeek(
            ContinuousLyricsPolicy.TrackSegmentSpan seg, int relativeIndex, long origMs, boolean wasPlaying) {
        Object controller = getPlayerController();
        if (controller == null || seg == null) {
            Log.w(TAG, "controllerCrossTrackSeek no controller");
            return false;
        }
        try {
            Class<?> iface = Class.forName(
                    "com.apple.android.music.playback.controller.MediaPlayerController");
            boolean byQueueId = seg.queueId != 0L && queueContainsId(iface, controller, seg.queueId);
            boolean skipped;
            if (byQueueId) {
                iface.getMethod("skipToQueueItemWithId", long.class).invoke(controller, seg.queueId);
                skipped = true;
            } else if (relativeIndex == -1) {
                iface.getMethod("skipToPreviousItem").invoke(controller);
                skipped = true;
            } else if (relativeIndex == 1) {
                iface.getMethod("skipToNextItem").invoke(controller);
                skipped = true;
            } else {
                skipped = false;
            }
            if (!skipped) {
                Log.w(TAG, "controllerCrossTrackSeek no track adamId=" + seg.adamId
                        + " queueId=" + seg.queueId + " role=" + seg.role);
                return false;
            }
            iface.getMethod("seekToPosition", long.class).invoke(controller, origMs);
            if (!wasPlaying) {
                iface.getMethod("play").invoke(controller);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "controllerCrossTrackSeek failed", t);
            return false;
        }
    }

    private static boolean queueContainsId(Class<?> controllerIface, Object controller, long queueId) {
        try {
            Object items = controllerIface.getMethod("getAllQueueItems").invoke(controller);
            if (!(items instanceof List)) return false;
            Class<?> itemIface = Class.forName(
                    "com.apple.android.music.playback.model.PlayerQueueItem");
            Method getQid = itemIface.getMethod("getPlaybackQueueId");
            for (Object item : (List<?>) items) {
                if (item == null) continue;
                long qid = asLong(getQid.invoke(item), 0L);
                if (qid == queueId) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static long readFragmentPlaybackItemId(Object fragment) {
        try {
            Object item = getFragmentPlaybackItem(fragment);
            if (item == null) return -1L;
            return parseLongSafe(asString(callNoArgs(item, "getId")), -1L);
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static long getSongInfoQueueId(Object songInfoPtr) {
        Object nativeSong = callNoArgs(songInfoPtr, "get");
        return asLong(callNoArgs(nativeSong, "getQueueId"), 0L);
    }

    private static String getSongInfoScript(Object songInfoPtr) {
        Object nativeSong = callNoArgs(songInfoPtr, "get");
        String s = asString(callNoArgs(nativeSong, "getScript"));
        return s.isEmpty() ? null : s;
    }

    private static long estimateDurationFromSongInfo(Object songInfoPtr) {
        try {
            Object nativeSong = callNoArgs(songInfoPtr, "get");
            Object sections = callNoArgs(nativeSong, "getSections");
            if (sections == null) return 0L;
            long count = asLong(callNoArgs(sections, "size"), 0L);
            long maxEnd = 0L;
            for (long i = 0; i < count; i++) {
                Object secPtr = callOneArg(sections, "get", long.class, i);
                Object sec = callNoArgs(secPtr, "get");
                long end = asLong(callNoArgs(sec, "getEnd"), 0L);
                if (end > maxEnd) maxEnd = end;
            }
            return maxEnd;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static Class<?> getSongInfoPtrClass() {
        if (cachedSongInfoPtrClass == null) {
            try {
                cachedSongInfoPtrClass = Class.forName(
                        "com.apple.android.music.ttml.javanative.model.SongInfo$SongInfoPtr");
            } catch (ClassNotFoundException ignored) {
            }
        }
        return cachedSongInfoPtrClass;
    }

    private static Field findFieldByType(Class<?> cls, Class<?> targetType) {
        if (cls == null || targetType == null) return null;
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == targetType) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field findN8cField(Class<?> cls) {
        if (cls == null) return null;
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            Class<?> t = f.getType();
            if (t.isPrimitive() || t.getName().startsWith("java.") || t.getName().startsWith("android.")) continue;
            for (Field inner : t.getDeclaredFields()) {
                if (inner.getType().getName().endsWith("LyricsSectionVector")) {
                    f.setAccessible(true);
                    return f;
                }
            }
        }
        return null;
    }

    private static Field findDeclaredField(Class<?> cls, String name) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Object getField(Object target, String name) {
        if (target == null) return null;
        try {
            Field f = findDeclaredField(target.getClass(), name);
            return f != null ? f.get(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object callNoArgs(Object target, String methodName) {
        if (target == null) return null;
        try {
            Method m = findMethod(target.getClass(), methodName);
            return m != null ? m.invoke(target) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object callOneArg(Object target, String methodName, Class<?> paramType, Object arg)
            throws ReflectiveOperationException {
        Method m = findMethod(target.getClass(), methodName, paramType);
        if (m == null) throw new NoSuchMethodException(target.getClass().getName() + "." + methodName);
        return m.invoke(target, arg);
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
        }
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static String asString(Object obj) {
        return obj == null ? "" : String.valueOf(obj).trim();
    }

    private static long asLong(Object obj, long fallback) {
        return obj instanceof Number ? ((Number) obj).longValue() : fallback;
    }

    private static int asInt(Object obj, int fallback) {
        return obj instanceof Number ? ((Number) obj).intValue() : fallback;
    }

    private static boolean asBoolean(Object obj, boolean fallback) {
        return obj instanceof Boolean ? (Boolean) obj : fallback;
    }

    private static long parseLongSafe(String s, long fallback) {
        if (s == null || s.isEmpty()) return fallback;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}