package com.waydefu.adshield;

import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe in-process state store shared between AdShieldVpnService, MainActivity, and TileService.
 * Maintains atomic counters and recent logs under a single lock so recordQuery/getSnapshot/clearLogs never race.
 */
public final class VpnStateStore {

    /**
     * Mutually exclusive DNS lookup outcomes per docs/STATS_MODEL.md.
     */
    public enum Outcome {
        BLOCKED,
        ALLOWED,
        FAILED,
        PAUSED
    }

    public static final class QueryEntry {
        public final long timestampMs;
        public final String domain;
        public final Outcome outcome;
        public final boolean cacheHit;

        public QueryEntry(long timestampMs, String domain, Outcome outcome, boolean cacheHit) {
            this.timestampMs = timestampMs;
            this.domain = domain;
            this.outcome = outcome;
            this.cacheHit = cacheHit;
        }

        public boolean isBlocked() {
            return outcome == Outcome.BLOCKED;
        }
    }

    /**
     * Point-in-time consistent snapshot of counters and recent events.
     */
    public static final class StatsSnapshot {
        public final long blocked;
        public final long allowed;
        public final long failed;
        public final long paused;
        public final long rawBlocked;
        public final long rawAllowed;
        public final long rawFailed;
        public final long rawPaused;
        public final long cacheHits;
        public final List<QueryEntry> recentQueries;

        public StatsSnapshot(
                long blocked,
                long allowed,
                long failed,
                long paused,
                long rawBlocked,
                long rawAllowed,
                long rawFailed,
                long rawPaused,
                long cacheHits,
                List<QueryEntry> recentQueries) {
            this.blocked = blocked;
            this.allowed = allowed;
            this.failed = failed;
            this.paused = paused;
            this.rawBlocked = rawBlocked;
            this.rawAllowed = rawAllowed;
            this.rawFailed = rawFailed;
            this.rawPaused = rawPaused;
            this.cacheHits = cacheHits;
            this.recentQueries = recentQueries;
        }

        public long getRawTotal() {
            return rawBlocked + rawAllowed + rawFailed + rawPaused;
        }

        public long getDedupTotal() {
            return blocked + allowed + failed + paused;
        }
    }

    public interface Listener {
        void onStateChanged();
    }

    public static final int MAX_LOG_ENTRIES = 150;
    public static final long BURST_DEDUP_WINDOW_MS = 1500L;
    private static final int MAX_DEDUP_KEYS = 64;

    private static final class Holder {
        static final VpnStateStore INSTANCE = new VpnStateStore();
    }

    private final Handler mainHandler = createMainHandlerOrNull();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong pausedUntilMs = new AtomicLong(0L);

    // All counter fields and collections below are guarded strictly by stateLock.
    private final Object stateLock = new Object();
    private long blockedCount = 0L;
    private long allowedCount = 0L;
    private long failedCount = 0L;
    private long pausedCount = 0L;
    private long rawBlockedCount = 0L;
    private long rawAllowedCount = 0L;
    private long rawFailedCount = 0L;
    private long rawPausedCount = 0L;
    private long cacheHitCount = 0L;

    private final Deque<QueryEntry> recentQueries = new ArrayDeque<>(MAX_LOG_ENTRIES);
    private final LinkedHashMap<String, Long> recentBurstMap = new LinkedHashMap<String, Long>(MAX_DEDUP_KEYS, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > MAX_DEDUP_KEYS;
        }
    };

    private volatile boolean notifyScheduled = false;

    private VpnStateStore() {}

    public static VpnStateStore getInstance() {
        return Holder.INSTANCE;
    }

    private static Handler createMainHandlerOrNull() {
        try {
            Looper looper = Looper.getMainLooper();
            return (looper != null) ? new Handler(looper) : null;
        } catch (Throwable ignored) {
            return null;
        }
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

    /**
     * Computes DNS block ratio = blocked / (blocked + allowed).
     * Failed and paused outcomes are excluded from denominator. Zero denominator returns "0%".
     */
    public static String formatBlockRate(long blocked, long allowed) {
        long total = blocked + allowed;
        if (total <= 0L || blocked <= 0L) {
            return "0%";
        }
        double pct = (blocked * 100.0) / total;
        if (pct < 10.0) {
            return String.format(Locale.US, "%.1f%%", pct);
        }
        return Math.round(pct) + "%";
    }

    public void recordQuery(String domain, Outcome outcome) {
        recordQuery(domain, outcome, false, System.currentTimeMillis());
    }

    public void recordQuery(String domain, Outcome outcome, boolean cacheHit) {
        recordQuery(domain, outcome, cacheHit, System.currentTimeMillis());
    }

    /**
     * Records a DNS lookup atomically with both raw and 1.5s burst-deduplicated counters.
     * Cache hit is tracked as an orthogonal dimension and never double-counts total queries.
     */
    public void recordQuery(String domain, Outcome outcome, boolean cacheHit, long nowMs) {
        if (outcome == null) return;
        String safeDomain = (domain != null && !domain.isEmpty()) ? domain : "(unknown)";
        String dedupKey = outcome.ordinal() + ":" + safeDomain;
        boolean recordedDedupEvent = false;

        synchronized (stateLock) {
            switch (outcome) {
                case BLOCKED: rawBlockedCount++; break;
                case ALLOWED: rawAllowedCount++; break;
                case FAILED:  rawFailedCount++;  break;
                case PAUSED:  rawPausedCount++;  break;
            }
            if (cacheHit) {
                cacheHitCount++;
            }

            Long prev = recentBurstMap.get(dedupKey);
            if (prev == null || (nowMs - prev) >= BURST_DEDUP_WINDOW_MS || nowMs < prev) {
                recentBurstMap.put(dedupKey, nowMs);
                switch (outcome) {
                    case BLOCKED: blockedCount++; break;
                    case ALLOWED: allowedCount++; break;
                    case FAILED:  failedCount++;  break;
                    case PAUSED:  pausedCount++;  break;
                }
                recentQueries.addFirst(new QueryEntry(nowMs, safeDomain, outcome, cacheHit));
                while (recentQueries.size() > MAX_LOG_ENTRIES) {
                    recentQueries.removeLast();
                }
                recordedDedupEvent = true;
            }
        }

        if (recordedDedupEvent) {
            scheduleThrottledNotify();
        }
    }

    public StatsSnapshot getSnapshot() {
        synchronized (stateLock) {
            return new StatsSnapshot(
                    blockedCount,
                    allowedCount,
                    failedCount,
                    pausedCount,
                    rawBlockedCount,
                    rawAllowedCount,
                    rawFailedCount,
                    rawPausedCount,
                    cacheHitCount,
                    new ArrayList<>(recentQueries));
        }
    }

    public void clearLogs() {
        synchronized (stateLock) {
            recentQueries.clear();
            recentBurstMap.clear();
            blockedCount = 0L;
            allowedCount = 0L;
            failedCount = 0L;
            pausedCount = 0L;
            rawBlockedCount = 0L;
            rawAllowedCount = 0L;
            rawFailedCount = 0L;
            rawPausedCount = 0L;
            cacheHitCount = 0L;
        }
        notifyNow();
    }

    private void scheduleThrottledNotify() {
        if (mainHandler == null) {
            for (Listener l : listeners) {
                l.onStateChanged();
            }
            return;
        }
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
        if (mainHandler == null) {
            for (Listener l : listeners) {
                l.onStateChanged();
            }
            return;
        }
        mainHandler.post(() -> {
            for (Listener l : listeners) {
                l.onStateChanged();
            }
        });
    }
}
