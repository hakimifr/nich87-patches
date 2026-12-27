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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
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

    private static final Set<Long> IN_FLIGHT_PREFETCH = Collections.synchronizedSet(new HashSet<>());

    private static final Map<Object, ActiveMerged> MERGED_BY_SONG_PTR =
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

    private static final class TrackInfo {
        final long adamId;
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
            return new TrackInfo(
                    adamId, queueId, timelineIndex, durationMs, newTtml,
                    lyricsId, script, hasLyrics, offlinePath);
        }
    }

    private static final class ActiveMerged {
        final ContinuousLyricsPolicy.MergedLyrics layout;
        volatile long activeAdamId;
        volatile long activeClockOffsetMs;
        volatile int activeSegmentIndex;
        final long currentToNextOffsetMs;

        ActiveMerged(
                ContinuousLyricsPolicy.MergedLyrics layout,
                long activeAdamId,
                long activeClockOffsetMs,
                int activeSegmentIndex,
                long currentToNextOffsetMs) {
            this.layout = layout;
            this.activeAdamId = activeAdamId;
            this.activeClockOffsetMs = activeClockOffsetMs;
            this.activeSegmentIndex = activeSegmentIndex;
            this.currentToNextOffsetMs = currentToNextOffsetMs;
        }
    }

    private static final class FragmentSession {
        Object currentSongPtr;
        TrackInfo prevTrack;
        TrackInfo curTrack;
        TrackInfo nextTrack;
        long pendingNextAdamId = -1L;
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
            long timing = LrclibReflection.getSongInfoTiming(songInfoPtr);
            if (timing != 1L && timing != 2L) return; // Only line-synced or word-synced lyrics

            long adamId = LrclibReflection.getSongInfoAdamId(songInfoPtr);
            if (adamId <= 0L) return;

            String origTtml = OfficialLyricsPronunciation.getOriginalTtml(songInfoPtr);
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
            boolean sameCurrent = session.curTrack != null && session.curTrack.adamId == adamId;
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
                session.currentSongPtr = songInfoPtr;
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

            session.currentSongPtr = songInfoPtr;
            session.prevTrack = prevCandidate;
            session.curTrack = curInfo;
            session.nextTrack = null;
            session.pendingNextAdamId = -1L;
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

            long playingId = readFragmentPlaybackItemId(fragment);
            if (playingId > 0L && playingId != session.curTrack.adamId
                    && (session.nextTrack == null || playingId != session.nextTrack.adamId)
                    && (session.prevTrack == null || playingId != session.prevTrack.adamId)) {
                invalidateSession(fragment);
                clearStaleLyricsAdapter(fragment);
                return;
            }

            Object mediaBrowser = LrclibReflection.getMediaBrowser(fragment);
            if (mediaBrowser == null) return;
            int curIdx = asInt(callNoArgs(mediaBrowser, "Q"), -1);
            int windowCount = asInt(callNoArgs(timeline, "o"), 0);
            int repeatMode = asInt(callNoArgs(mediaBrowser, "getRepeatMode"), 0);
            int nextIdx = computeNextIndex(curIdx, windowCount, repeatMode);
            TrackInfo nextMeta = nextIdx >= 0 ? readTimelineTrack(timeline, nextIdx) : null;
            if (nextMeta != null && nextMeta.adamId == session.curTrack.adamId) {
                nextMeta = null;
            }

            TrackInfo prevNext = session.nextTrack;
            boolean same = prevNext != null && nextMeta != null
                    && prevNext.adamId == nextMeta.adamId
                    && prevNext.durationMs == nextMeta.durationMs
                    && prevNext.hasLyrics == nextMeta.hasLyrics
                    && java.util.Objects.equals(prevNext.offlinePath, nextMeta.offlinePath)
                    && prevNext.ttml != null;
            if (same) return;

            boolean hadNext = session.nextTrack != null;
            session.nextTrack = null;
            session.pendingNextAdamId = -1L;
            int token = ++session.prefetchToken;
            if (hadNext) {
                rebuildAndAttachMerged(fragment, session, token);
            }
            if (nextMeta != null) {
                scheduleNextTrackForSession(
                        fragment, session, mediaBrowser, timeline, curIdx, windowCount, repeatMode, token);
            }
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
            ensureFragmentReflection(fragment);
            Object playbackItem = getFragmentPlaybackItem(fragment);
            if (playbackItem == null) return false;

            long newAdamId = parseLongSafe(asString(callNoArgs(playbackItem, "getId")), -1L);
            if (newAdamId <= 0L) return false;
            long newQueueId = asLong(callNoArgs(playbackItem, "getQueueId"), 0L);

            Object songPtr = getFragmentSongInfoPtr(fragment);
            ActiveMerged active = songPtr != null ? MERGED_BY_SONG_PTR.get(songPtr) : null;
            ContinuousLyricsPolicy.TrackSegmentSpan seg =
                    active != null ? active.layout.findSegmentByAdamId(newAdamId) : null;
            if (songPtr == null || active == null) return false;
            if (seg == null) {
                invalidateSession(fragment);
                return false;
            }
            if (active.activeAdamId == newAdamId) {
                active.activeClockOffsetMs = seg.startOffsetMs;
                active.activeSegmentIndex = active.layout.segments.indexOf(seg);
                triggerProcessEvents(fragment);
                return true;
            }

            active.activeAdamId = newAdamId;
            active.activeClockOffsetMs = seg.startOffsetMs;
            active.activeSegmentIndex = active.layout.segments.indexOf(seg);

            Object nativeSong = callNoArgs(songPtr, "get");
            if (nativeSong != null) {
                callOneArg(nativeSong, "setAdamId", long.class, newAdamId);
                if (newQueueId != 0L) {
                    callOneArg(nativeSong, "setQueueId", long.class, newQueueId);
                }
            }

            Object mediaBrowser = LrclibReflection.getMediaBrowser(fragment);
            long mbDurMs = readMediaBrowserDurationMs(mediaBrowser);
            long playerDurMs = readPlayerDurationMs(mediaBrowser, mbDurMs);
            long freshDurationMs = playerDurMs > 0L ? playerDurMs : mbDurMs;
            if (freshDurationMs <= 0L) freshDurationMs = readPlaybackItemDurationMs(fragment);

            // Advance rolling session window, rebuild immediately, then prefetch next.
            FragmentSession session = getOrCreateSession(fragment);
            TrackInfo oldCur = session.curTrack;
            boolean fromNext = session.nextTrack != null && session.nextTrack.adamId == newAdamId;
            boolean fromPrev = !fromNext && session.prevTrack != null && session.prevTrack.adamId == newAdamId;
            TrackInfo newCur = null;
            if (fromNext) {
                newCur = session.nextTrack;
            } else if (fromPrev) {
                newCur = session.prevTrack;
            } else {
                String cachedTtml = TTML_CACHE.get(newAdamId);
                if (cachedTtml != null) {
                    newCur = new TrackInfo(
                            newAdamId, newQueueId, seg.timelineIndex, seg.durationMs,
                            cachedTtml, "", oldCur != null ? oldCur.script : null, true, null);
                }
            }
            if (newCur == null) {
                String cachedTtml = TTML_CACHE.get(newAdamId);
                if (cachedTtml != null) {
                    newCur = new TrackInfo(
                            newAdamId, newQueueId, seg.timelineIndex,
                            freshDurationMs > 0L ? freshDurationMs : seg.durationMs,
                            cachedTtml, oldCur != null ? oldCur.lyricsId : "",
                            oldCur != null ? oldCur.script : null, true, null);
                }
            } else if (freshDurationMs > 0L || newQueueId != 0L) {
                newCur = new TrackInfo(
                        newCur.adamId,
                        newQueueId != 0L ? newQueueId : newCur.queueId,
                        newCur.timelineIndex,
                        freshDurationMs > 0L ? freshDurationMs : newCur.durationMs,
                        newCur.ttml,
                        newCur.lyricsId,
                        newCur.script,
                        newCur.hasLyrics,
                        newCur.offlinePath);
            }
            if (newCur != null) {
                if (fromPrev) {
                    // Jumped back to previous track: the track we left becomes the next track.
                    session.prevTrack = null;
                    session.curTrack = newCur;
                    session.nextTrack = (oldCur != null && oldCur.adamId != newAdamId
                            && oldCur.ttml != null) ? oldCur : null;
                } else {
                    session.prevTrack = (oldCur != null && oldCur.adamId != newAdamId) ? oldCur : null;
                    session.curTrack = newCur;
                    session.nextTrack = null;
                }
                session.pendingNextAdamId = -1L;
                int token = ++session.prefetchToken;
                // Rebuild synchronously so the previous track trims immediately instead of waiting
                // for the new next-track TTML prefetch to complete.
                rebuildAndAttachMerged(fragment, session, token);
                triggerProcessEvents(fragment);
                if (mediaBrowser != null) {
                    Object timeline = callNoArgs(mediaBrowser, "getCurrentTimeline");
                    int curIdx = asInt(callNoArgs(mediaBrowser, "Q"), -1);
                    int windowCount = timeline != null ? asInt(callNoArgs(timeline, "o"), 0) : 0;
                    int repeatMode = asInt(callNoArgs(mediaBrowser, "getRepeatMode"), 0);
                    scheduleNextTrackForSession(fragment, session, mediaBrowser, timeline, curIdx, windowCount, repeatMode, token);
                }
            } else {
                triggerProcessEvents(fragment);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "onTrackChangedInFragment failed", t);
            return false;
        }
    }

    public static long getClockOffsetMs(Object songInfoPtr) {
        if (!isEnabled() || songInfoPtr == null) return 0L;
        ActiveMerged active = MERGED_BY_SONG_PTR.get(songInfoPtr);
        return active != null ? active.activeClockOffsetMs : 0L;
    }

    public static long unshiftDeadlineMs(Object songInfoPtr, long deadlineMs) {
        if (!isEnabled() || deadlineMs <= 0L || songInfoPtr == null) return deadlineMs;
        long offset = getClockOffsetMs(songInfoPtr);
        if (offset <= 0L) return deadlineMs;
        return Math.max(0L, deadlineMs - offset);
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

        List<ContinuousLyricsPolicy.TrackSegmentSpan> segs = active.layout.segments;
        if (viewType == 1) {
            if (lineIndex >= 0 && active.layout.isInterSongFooterLine(lineIndex)) {
                ContinuousLyricsPolicy.TrackSegmentSpan seg = active.layout.findSegmentForLine(lineIndex);
                int segIdx = seg != null ? segs.indexOf(seg) : 0;
                long id = seg != null ? seg.adamId : 0L;
                return 0x4000000000000000L
                        | ((id & 0x3FFFFFFFFL) << 20)
                        | ((segIdx & 0xFL) << 16)
                        | (lineIndex & 0xFFFFL);
            }
            int segIdx = Math.max(0, segs.size() - 1);
            long id = segs.isEmpty() ? 0L : segs.get(segIdx).adamId;
            return 0x6000000000000000L
                    | ((id & 0x3FFFFFFFFL) << 20)
                    | ((segIdx & 0xFL) << 16);
        }

        if ((viewType == 3 || viewType == 0) && lineIndex >= 0) {
            ContinuousLyricsPolicy.TrackSegmentSpan seg = active.layout.findSegmentForLine(lineIndex);
            if (seg != null) {
                int segIdx = Math.max(0, segs.indexOf(seg));
                long localLine = Math.max(0, lineIndex - seg.firstLineIndex);
                return ((seg.adamId & 0x3FFFFFFFFL) << 27)
                        | ((segIdx & 0x7L) << 24)
                        | (localLine & 0xFFFFFFL);
            }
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
            if (seg.adamId == active.activeAdamId) {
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
            final Object fragment = findFragmentForAdapter(adapter, songPtr);

            // MediaPlaybackManager leaves MediaBrowser.seekTo(index, pos) as a no-op and its session
            // timeline drops previous items; use the local MediaPlayerController's full queue instead.
            if (controllerCrossTrackSeek(seg, origMs, playWhenReady)) {
                applyProactiveTrackSwitch(fragment, seg);
            }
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
        if (nextMeta == null || nextMeta.adamId <= 0L) {
            session.pendingNextAdamId = -1L;
            return;
        }
        if (session.curTrack != null && nextMeta.adamId == session.curTrack.adamId) {
            session.pendingNextAdamId = -1L;
            return;
        }
        if (!nextMeta.hasLyrics) {
            session.pendingNextAdamId = -1L;
            return;
        }
        if (session.nextTrack != null && session.nextTrack.adamId == nextMeta.adamId
                && session.nextTrack.ttml != null && session.nextTrack.durationMs == nextMeta.durationMs) {
            session.pendingNextAdamId = -1L;
            return;
        }

        String cached = TTML_CACHE.get(nextMeta.adamId);
        if (cached != null) {
            session.pendingNextAdamId = -1L;
            session.nextTrack = nextMeta.withTtml(cached);
            rebuildAndAttachMerged(fragment, session, token);
            return;
        }

        session.pendingNextAdamId = nextMeta.adamId;
        if (!IN_FLIGHT_PREFETCH.add(nextMeta.adamId)) {
            return;
        }

        String[] langs = buildSystemLyricsLanguages(fragment);
        String[] scripts = buildSystemLyricsScripts();
        PREFETCH_EXECUTOR.execute(() -> {
            try {
                String fetched = fetchTrackTtml(nextMeta, langs, scripts);
                if (fetched != null && !fetched.trim().isEmpty()) {
                    TTML_CACHE.put(nextMeta.adamId, fetched);
                    MAIN.post(() -> {
                        FragmentSession curSession = SESSIONS.get(fragment);
                        if (curSession == null || curSession.curTrack == null) return;
                        if (curSession.pendingNextAdamId != nextMeta.adamId) return;
                        curSession.pendingNextAdamId = -1L;
                        curSession.nextTrack = nextMeta.withTtml(fetched);
                        rebuildAndAttachMerged(fragment, curSession, curSession.prefetchToken);
                    });
                } else {
                    MAIN.post(() -> {
                        FragmentSession curSession = SESSIONS.get(fragment);
                        if (curSession != null && curSession.pendingNextAdamId == nextMeta.adamId) {
                            curSession.pendingNextAdamId = -1L;
                        }
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "Prefetch failed for adamId=" + nextMeta.adamId, t);
                MAIN.post(() -> {
                    FragmentSession curSession = SESSIONS.get(fragment);
                    if (curSession != null && curSession.pendingNextAdamId == nextMeta.adamId) {
                        curSession.pendingNextAdamId = -1L;
                    }
                });
            } finally {
                IN_FLIGHT_PREFETCH.remove(nextMeta.adamId);
            }
        });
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

            long prevToCur = 0L;
            if (prevInput != null) {
                Long cf = lookupCrossfadeOffset(session.prevTrack, session.curTrack);
                prevToCur = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(
                        0L, prevInput.durationMs, cf != null ? cf : 0L);
            }
            long curToNext = 0L;
            if (nextInput != null) {
                Long cf = lookupCrossfadeOffset(session.curTrack, session.nextTrack);
                curToNext = ContinuousLyricsPolicy.computeNextTrackStartOffsetMs(
                        0L, curInput.durationMs, cf != null ? cf : 0L);
            }

            ContinuousLyricsPolicy.MergedLyrics merged =
                    ContinuousLyricsPolicy.mergeTracks(window, prevToCur, curToNext);
            if (merged == null || merged.ttml == null || merged.ttml.isEmpty()) return;

            Object newSongPtr = LrclibReflection.parseTtmlToSongInfoPtr(
                    merged.ttml,
                    session.curTrack.adamId,
                    session.curTrack.queueId,
                    session.curTrack.lyricsId,
                    session.curTrack.script);
            if (newSongPtr == null) return;

            ContinuousLyricsPolicy.TrackSegmentSpan curSpan =
                    merged.findSegmentByRole(ContinuousLyricsPolicy.SegmentRole.CURRENT);
            if (curSpan == null) return;

            ActiveMerged newActive = new ActiveMerged(
                    merged,
                    session.curTrack.adamId,
                    curSpan.startOffsetMs,
                    merged.segments.indexOf(curSpan),
                    curToNext);

            applyMergedToAdapter(fragment, recycler, adapter, session, newSongPtr, newActive);
        } catch (Throwable t) {
            Log.w(TAG, "rebuildAndAttachMerged failed", t);
        }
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
            FragmentSession session,
            Object newSongPtr,
            ActiveMerged newActive) throws Exception {
        Object oldSongPtr = getFragmentSongInfoPtr(fragment);
        ActiveMerged oldActive = oldSongPtr != null ? MERGED_BY_SONG_PTR.get(oldSongPtr) : null;

        int removedTopLines = 0;
        if (oldActive != null
                && !oldActive.layout.segments.isEmpty()
                && !newActive.layout.segments.isEmpty()) {
            ContinuousLyricsPolicy.TrackSegmentSpan oldFirst = oldActive.layout.segments.get(0);
            ContinuousLyricsPolicy.TrackSegmentSpan newFirst = newActive.layout.segments.get(0);
            if (oldFirst.adamId != newFirst.adamId && oldFirst.footerLineIndex >= 0) {
                removedTopLines = oldFirst.footerLineIndex + 1;
            }
        }
        int oldInterlude = getAdapterInterludeIndex(oldAdapter);
        int removedTopRows = removedTopLines
                + ((oldInterlude >= 0 && oldInterlude < removedTopLines) ? 1 : 0);

        // Preserve the visible lines across the adapter swap so the handoff does not jump to
        // the start of the merged document while the new track's first lyric has not begun.
        int anchorPos = -1;
        int anchorTopPx = 0;
        Object layoutMgr = getFragmentLayoutManager(fragment);
        if (layoutMgr != null) {
            anchorPos = asInt(callNoArgs(layoutMgr, "e1"), -1);
            if (anchorPos >= 0 && recycler.getChildCount() > 0) {
                View firstChild = recycler.getChildAt(0);
                if (firstChild != null) {
                    anchorTopPx = firstChild.getTop() - recycler.getPaddingTop();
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
        updateAdapterFields(newAdapter, newSongPtr, newActive.layout, 0);

        setFragmentAdapter(fragment, newAdapter);
        setFragmentSongInfoPtr(fragment, newSongPtr);
        session.currentSongPtr = newSongPtr;
        MERGED_BY_SONG_PTR.put(newSongPtr, newActive);
        LyricsInterludes.setActiveSong(newSongPtr);
        if (oldSongPtr != null && oldSongPtr != newSongPtr) {
            MERGED_BY_SONG_PTR.remove(oldSongPtr);
        }

        clearRecycledViewPool(recycler);
        Class<?> recyclerAdapterCls = Class.forName("androidx.recyclerview.widget.RecyclerView$f");
        Method setAdapter = findMethod(recycler.getClass(), "setAdapter", recyclerAdapterCls);
        if (setAdapter != null) setAdapter.invoke(recycler, newAdapter);

        if (layoutMgr != null && anchorPos >= 0) {
            int targetPos = Math.max(0, anchorPos - removedTopRows);
            Method scrollToPosWithOffset = findMethod(layoutMgr.getClass(), "u1", int.class, int.class);
            if (scrollToPosWithOffset != null) {
                scrollToPosWithOffset.invoke(layoutMgr, targetPos, anchorTopPx);
            }
        }

        if (newAdapter instanceof LyricsBlur.Adapter) {
            LyricsBlur.onRowsChanged((LyricsBlur.Adapter) newAdapter);
        }
        triggerProcessEvents(fragment);
        final Object frag = fragment;
        MAIN.postDelayed(() -> triggerProcessEvents(frag), 150);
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
                    fragment, recycler, adapter, desiredAdapter, session, newSongPtr, newActive);
            return;
        }

        int oldLineCount = getAdapterLineCount(adapter);
        int oldInterlude = getAdapterInterludeIndex(adapter);
        int oldAdapterCount = oldLineCount + (oldInterlude >= 0 ? 2 : 1);

        if (oldActive == null) {
            // Adapter currently holds a native/unmerged SongInfoPtr. Use the adapter's own setter so
            // n8c, writers, duet map, timing flags and active state reset cleanly.
            setFragmentSongInfoPtr(fragment, newSongPtr);
            session.currentSongPtr = newSongPtr;
            MERGED_BY_SONG_PTR.put(newSongPtr, newActive);
            LyricsInterludes.setActiveSong(newSongPtr);
            callOneArg(adapter, "R", getSongInfoPtrClass(), newSongPtr);
            if (adapter instanceof LyricsBlur.Adapter) {
                LyricsBlur.onRowsChanged((LyricsBlur.Adapter) adapter);
            }
            triggerProcessEvents(fragment);
            return;
        }

        int removedTopLines = 0;
        if (!oldActive.layout.segments.isEmpty() && !newActive.layout.segments.isEmpty()) {
            ContinuousLyricsPolicy.TrackSegmentSpan oldFirst = oldActive.layout.segments.get(0);
            ContinuousLyricsPolicy.TrackSegmentSpan newFirst = newActive.layout.segments.get(0);
            if (oldFirst.adamId != newFirst.adamId && oldFirst.footerLineIndex >= 0) {
                removedTopLines = oldFirst.footerLineIndex + 1;
            }
        }
        int removedTopRows = removedTopLines
                + ((oldInterlude >= 0 && oldInterlude < removedTopLines) ? 1 : 0);

        // Capture scroll anchor if we are trimming rows off the top.
        int anchorPos = -1;
        int anchorTopPx = 0;
        Object layoutMgr = getFragmentLayoutManager(fragment);
        if (removedTopRows > 0 && layoutMgr != null) {
            anchorPos = asInt(callNoArgs(layoutMgr, "e1"), -1);
            if (anchorPos >= 0 && recycler.getChildCount() > 0) {
                View firstChild = recycler.getChildAt(0);
                if (firstChild != null) {
                    anchorTopPx = firstChild.getTop() - recycler.getPaddingTop();
                }
            }
        }

        // Swap SongInfoPtr on fragment & adapter, rebuild n8c, writers, duet map, timing flags.
        setFragmentSongInfoPtr(fragment, newSongPtr);
        session.currentSongPtr = newSongPtr;
        MERGED_BY_SONG_PTR.put(newSongPtr, newActive);
        LyricsInterludes.setActiveSong(newSongPtr);

        updateAdapterFields(adapter, newSongPtr, newActive.layout, removedTopLines);

        int newLineCount = getAdapterLineCount(adapter);
        int newInterlude = getAdapterInterludeIndex(adapter);
        if (newInterlude > newLineCount) {
            setAdapterInterludeIndex(adapter, -1);
            newInterlude = -1;
        }
        int newAdapterCount = newLineCount + (newInterlude >= 0 ? 2 : 1);

        if (removedTopRows > 0) {
            int remainingAfterRemove = Math.max(0, oldAdapterCount - removedTopRows);
            notifyAdapterRemoved(adapter, 0, removedTopRows);
            if (remainingAfterRemove > 0) {
                notifyAdapterChanged(adapter, remainingAfterRemove - 1, 1);
            }
            int inserted = newAdapterCount - remainingAfterRemove;
            if (inserted > 0) {
                notifyAdapterInserted(adapter, remainingAfterRemove, inserted);
            }
            if (layoutMgr != null && anchorPos >= 0) {
                Method scrollToPosWithOffset = findMethod(layoutMgr.getClass(), "u1", int.class, int.class);
                if (scrollToPosWithOffset != null) {
                    scrollToPosWithOffset.invoke(layoutMgr, Math.max(0, anchorPos - removedTopRows), anchorTopPx);
                }
            }
        } else if (newAdapterCount > oldAdapterCount && oldAdapterCount > 0) {
            // Pure live bottom append: zero flicker, zero animation reset.
            notifyAdapterChanged(adapter, oldAdapterCount - 1, 1);
            notifyAdapterInserted(adapter, oldAdapterCount, newAdapterCount - oldAdapterCount);
        } else if (newAdapterCount == oldAdapterCount && oldAdapterCount > 0) {
            // Crossfade offset refresh or equivalent in-place layout change: rebind rows.
            notifyAdapterChanged(adapter, 0, newAdapterCount);
        } else {
            notifyAdapterAllChanged(adapter);
        }

        if (adapter instanceof LyricsBlur.Adapter) {
            LyricsBlur.onRowsChanged((LyricsBlur.Adapter) adapter);
        }
    }

    private static void notifyAdapterAllChanged(Object adapter) {
        try {
            Method notifyAll = findMethod(adapter.getClass(), "g");
            if (notifyAll != null) notifyAll.invoke(adapter);
        } catch (Throwable ignored) {
        }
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
        session.pendingNextAdamId = -1L;
        session.currentSongPtr = null;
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
            ContinuousLyricsPolicy.MergedLyrics layout,
            int removedTopLines) throws Exception {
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
        Object newN8c = null;
        if (n8cField != null && sections != null) {
            Constructor<?> ctor = n8cField.getType().getDeclaredConstructor(sections.getClass());
            ctor.setAccessible(true);
            newN8c = ctor.newInstance(sections);
            n8cField.set(adapter, newN8c);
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

        // 5. Shift active line sets if top PREV segment was dropped
        if (removedTopLines > 0) {
            shiftAdapterActiveLineState(adapter, removedTopLines);
        }

        // 6. Rebuild duet map (d0) in kka if present
        rebuildKkaDuetMapIfNeeded(adapter, newSongPtr, newN8c);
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

    @SuppressWarnings("unchecked")
    private static void shiftAdapterActiveLineState(Object adapter, int delta) {
        Class<?> cls = adapter.getClass();
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            try {
                f.setAccessible(true);
                Class<?> type = f.getType();
                if (type == TreeSet.class) {
                    TreeSet<Integer> set = (TreeSet<Integer>) f.get(adapter);
                    if (set != null && !set.isEmpty()) {
                        List<Integer> shifted = new ArrayList<>(set.size());
                        for (Integer v : set) {
                            if (v != null && v - delta >= 0) shifted.add(v - delta);
                        }
                        set.clear();
                        set.addAll(shifted);
                    }
                } else if (type == LinkedHashSet.class) {
                    LinkedHashSet<Object> set = (LinkedHashSet<Object>) f.get(adapter);
                    if (set != null && !set.isEmpty()) {
                        List<Object> shifted = new ArrayList<>(set.size());
                        boolean allInts = true;
                        for (Object o : set) {
                            if (!(o instanceof Integer)) {
                                allInts = false;
                                break;
                            }
                            int v = (Integer) o - delta;
                            if (v >= 0) shifted.add(v);
                        }
                        if (allInts) {
                            set.clear();
                            set.addAll(shifted);
                        }
                    }
                } else if (type == SparseArray.class) {
                    SparseArray<Object> arr = (SparseArray<Object>) f.get(adapter);
                    if (arr != null && arr.size() > 0 && arr.valueAt(0) instanceof SortedSet) {
                        List<int[]> keys = new ArrayList<>(arr.size());
                        List<Object> vals = new ArrayList<>(arr.size());
                        for (int i = 0; i < arr.size(); i++) {
                            int k = arr.keyAt(i) - delta;
                            if (k >= 0) {
                                keys.add(new int[]{k});
                                vals.add(arr.valueAt(i));
                            }
                        }
                        arr.clear();
                        for (int i = 0; i < keys.size(); i++) {
                            arr.put(keys.get(i)[0], vals.get(i));
                        }
                    }
                } else if (type == Integer.class) {
                    Integer val = (Integer) f.get(adapter);
                    if (val != null) {
                        f.set(adapter, val - delta >= 0 ? val - delta : null);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // Shift interlude index field (F in kka, x in fvf)
        int interlude = getAdapterInterludeIndex(adapter);
        if (interlude >= 0) {
            setAdapterInterludeIndex(adapter, interlude - delta >= 0 ? interlude - delta : -1);
        }
    }

    private static void rebuildKkaDuetMapIfNeeded(Object adapter, Object songPtr, Object n8c) {
        if (n8c == null) return;
        try {
            // Only kka has method q0(SparseArray, String, int) -> kotlin.Pair and field d0 (SparseArray).
            Class<?> cls = adapter.getClass();
            Method q0 = findMethod(cls, "q0", SparseArray.class, String.class, int.class);
            Field d0Field = findDeclaredField(cls, "d0");
            if (q0 == null || d0Field == null) return;

            Object nativeSong = callNoArgs(songPtr, "get");
            Object agents = callNoArgs(nativeSong, "getAgents");
            if (agents == null) return;
            long agentCount = asLong(callNoArgs(agents, "size"), 0L);
            if (agentCount <= 1L) {
                d0Field.set(adapter, null);
                return;
            }

            int lineCount = asInt(callNoArgs(n8c, "b"), 0);
            SparseArray<Object> map = new SparseArray<>(lineCount);
            Class<?> agentItemClass = Class.forName(
                    "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel$a");
            Constructor<?> itemCtor = null;
            for (Constructor<?> c : agentItemClass.getDeclaredConstructors()) {
                Class<?>[] p = c.getParameterTypes();
                if (p.length == 3 && p[0] == String.class && p[2] == int.class) {
                    c.setAccessible(true);
                    itemCtor = c;
                    break;
                }
            }
            if (itemCtor == null) return;

            Method n8cGet = findMethod(n8c.getClass(), "a", int.class);
            boolean hasRightAligned = false;
            for (int i = 0; i < lineCount; i++) {
                Object linePtr = n8cGet.invoke(n8c, i);
                Object line = callNoArgs(linePtr, "get");
                if (line == null) continue;
                int lineId = asInt(callNoArgs(line, "getLineId"), i);
                String agent = asString(callNoArgs(line, "getAgent"));
                Object pair = q0.invoke(adapter, map, agent, lineId);
                if (pair == null) continue;
                int align = asInt(callNoArgs(pair, "component1"), 1);
                Object agentType = callNoArgs(pair, "component2");
                if (align == 6) hasRightAligned = true;
                map.put(lineId, itemCtor.newInstance(agent, agentType, align));
            }
            d0Field.set(adapter, hasRightAligned ? map : null);
        } catch (Throwable ignored) {
        }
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

    private static int getAdapterLineCount(Object adapter) {
        try {
            Field f = findN8cField(adapter.getClass());
            Object n8c = f != null ? f.get(adapter) : null;
            return n8c != null ? asInt(callNoArgs(n8c, "b"), 0) : 0;
        } catch (Throwable ignored) {
            return 0;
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
            ContinuousLyricsPolicy.TrackSegmentSpan seg, long origMs, boolean wasPlaying) {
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
            } else if (seg.role == ContinuousLyricsPolicy.SegmentRole.PREV) {
                iface.getMethod("skipToPreviousItem").invoke(controller);
                skipped = true;
            } else if (seg.role == ContinuousLyricsPolicy.SegmentRole.NEXT) {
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

    private static Object findFragmentForAdapter(Object adapter, Object songPtr) {
        List<Object> keys;
        synchronized (SESSIONS) {
            keys = new ArrayList<>(SESSIONS.keySet());
        }
        for (Object frag : keys) {
            if (frag == null) continue;
            try {
                if (getFragmentAdapter(frag) == adapter) return frag;
                if (songPtr != null && getFragmentSongInfoPtr(frag) == songPtr) return frag;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static void applyProactiveTrackSwitch(
            Object fragment, ContinuousLyricsPolicy.TrackSegmentSpan seg) {
        if (fragment == null || seg == null) return;
        try {
            FragmentSession session = SESSIONS.get(fragment);
            if (session == null || session.curTrack == null) return;
            TrackInfo oldCur = session.curTrack;
            if (oldCur.adamId == seg.adamId) return;

            TrackInfo target = null;
            if (seg.role == ContinuousLyricsPolicy.SegmentRole.PREV && session.prevTrack != null
                    && session.prevTrack.adamId == seg.adamId) {
                target = session.prevTrack;
            } else if (seg.role == ContinuousLyricsPolicy.SegmentRole.NEXT && session.nextTrack != null
                    && session.nextTrack.adamId == seg.adamId) {
                target = session.nextTrack;
            }
            if (target == null || target.ttml == null) {
                String cached = TTML_CACHE.get(seg.adamId);
                if (cached != null) {
                    target = new TrackInfo(seg.adamId, seg.queueId, seg.timelineIndex, seg.durationMs,
                            cached, "", oldCur.script, true, null);
                }
            }
            if (target == null || target.ttml == null) return;

            if (seg.role == ContinuousLyricsPolicy.SegmentRole.PREV) {
                session.prevTrack = null;
                session.curTrack = target;
                session.nextTrack = oldCur.ttml != null ? oldCur : null;
            } else {
                session.prevTrack = oldCur;
                session.curTrack = target;
                session.nextTrack = null;
            }
            session.pendingNextAdamId = -1L;
            int token = ++session.prefetchToken;
            rebuildAndAttachMerged(fragment, session, token);
            triggerProcessEvents(fragment);
            final Object frag = fragment;
            MAIN.postDelayed(() -> triggerProcessEvents(frag), 300);
            MAIN.postDelayed(() -> triggerProcessEvents(frag), 800);
        } catch (Throwable t) {
            Log.w(TAG, "applyProactiveTrackSwitch failed", t);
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

    private static void clearStaleLyricsAdapter(Object fragment) {
        try {
            if (getFragmentRecyclerView(fragment) == null) return;
            Method b2 = findMethod(fragment.getClass(), "B2", getSongInfoPtrClass(), boolean.class);
            if (b2 != null) {
                b2.invoke(fragment, null, false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "clearStaleLyricsAdapter failed", t);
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
