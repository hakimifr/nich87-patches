package app.voidhack.extension.applemusic.lyrics;

import android.os.Handler;

import java.util.WeakHashMap;

/**
 * Delays empty-line interlude transitions by {@code -suggestedLineOffset} so the preceding
 * lyric line finishes naturally instead of being cut off early by Apple Music's reading-lead offset.
 */
public final class LyricsInterludeTiming {
    static final long MAX_DELAY_MS = 1000L;

    private static final class Pending {
        final Handler handler;
        final Runnable task;

        Pending(Handler handler, Runnable task) {
            this.handler = handler;
            this.task = task;
        }
    }

    private static final WeakHashMap<Object, Pending> PENDING = new WeakHashMap<>();

    private LyricsInterludeTiming() {}

    public static void postLineUpdate(
            Object fragment,
            Handler handler,
            Runnable runnable,
            boolean isEmptyLineEvent,
            int suggestedLineOffsetMs) {
        if (handler == null || runnable == null) return;
        cancelPending(fragment);
        long delayMs = LyricsInterludeTimingPolicy.delayForInterlude(isEmptyLineEvent, suggestedLineOffsetMs);
        if (delayMs <= 0L) {
            handler.post(runnable);
            return;
        }
        Runnable wrapped = new Runnable() {
            @Override
            public void run() {
                synchronized (PENDING) {
                    Pending current = PENDING.get(fragment);
                    if (current != null && current.task == this) {
                        PENDING.remove(fragment);
                    }
                }
                runnable.run();
            }
        };
        synchronized (PENDING) {
            PENDING.put(fragment, new Pending(handler, wrapped));
        }
        handler.postDelayed(wrapped, delayMs);
    }

    public static void cancelPending(Object fragment) {
        if (fragment == null) return;
        Pending prev;
        synchronized (PENDING) {
            prev = PENDING.remove(fragment);
        }
        if (prev != null) {
            prev.handler.removeCallbacks(prev.task);
        }
    }
}
