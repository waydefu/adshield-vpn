package com.waydefu.adshield;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe in-process state store shared between AdShieldVpnService, MainActivity, and TileService.
 */
public final class VpnStateStore {

    public static final class QueryEntry {
        public final long timestampMs;
        public final String domain;
        public final boolean blocked;

        public QueryEntry(long timestampMs, String domain, boolean blocked) {
            this.timestampMs = timestampMs;
            this.domain = domain;
            this.blocked = blocked;
        }
    }

    public interface Listener {
        void onStateChanged();
    }

    private static final int MAX_LOG_ENTRIES = 150;
    private static final VpnStateStore INSTANCE = new VpnStateStore();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong pausedUntilMs = new AtomicLong(0L);
    private final AtomicLong blockedCount = new AtomicLong(0L);
    private final AtomicLong allowedCount = new AtomicLong(0L);
    private final Deque<QueryEntry> recentQueries = new ArrayDeque<>(MAX_LOG_ENTRIES);

    private volatile boolean notifyScheduled = false;

    private VpnStateStore() {}

    public static VpnStateStore getInstance() {
        return INSTANCE;
    }

    public void addListener(Listener listener) {
        listeners.addIfAbsent(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public boolean isRunning() {
        return running.get();
    }

    public void setRunning(boolean value) {
        running.set(value);
        if (!value) {
            pausedUntilMs.set(0L);
        }
        notifyNow();
    }

    public void pauseForMillis(long durationMs) {
        pausedUntilMs.set(System.currentTimeMillis() + durationMs);
        notifyNow();
    }

    public void resumeNow() {
        pausedUntilMs.set(0L);
        notifyNow();
    }

    public boolean isPaused() {
        long until = pausedUntilMs.get();
        if (until <= 0L) return false;
        if (System.currentTimeMillis() >= until) {
            pausedUntilMs.compareAndSet(until, 0L);
            return false;
        }
        return true;
    }

    public long getPauseRemainingSeconds() {
        long until = pausedUntilMs.get();
        long rem = until - System.currentTimeMillis();
        if (rem <= 0L) return 0L;
        return (rem + 999L) / 1000L;
    }

    public long getBlockedCount() {
        return blockedCount.get();
    }

    public long getAllowedCount() {
        return allowedCount.get();
    }

    public void recordQuery(String domain, boolean blocked) {
        if (blocked) {
            blockedCount.incrementAndGet();
        } else {
            allowedCount.incrementAndGet();
        }
        synchronized (recentQueries) {
            recentQueries.addFirst(new QueryEntry(System.currentTimeMillis(), domain, blocked));
            while (recentQueries.size() > MAX_LOG_ENTRIES) {
                recentQueries.removeLast();
            }
        }
        scheduleThrottledNotify();
    }

    public List<QueryEntry> getRecentQueriesSnapshot() {
        synchronized (recentQueries) {
            return new ArrayList<>(recentQueries);
        }
    }

    public void clearLogs() {
        synchronized (recentQueries) {
            recentQueries.clear();
        }
        blockedCount.set(0L);
        allowedCount.set(0L);
        notifyNow();
    }

    private void scheduleThrottledNotify() {
        if (notifyScheduled) return;
        notifyScheduled = true;
        mainHandler.postDelayed(() -> {
            notifyScheduled = false;
            for (Listener l : listeners) {
                l.onStateChanged();
            }
        }, 180);
    }

    public void notifyNow() {
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                l.onStateChanged();
            }
        });
    }
}
