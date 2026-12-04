package com.waydefu.adshield;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Thread-safe in-process state store shared between AdShieldVpnService, MainActivity, and TileService.
 * Coordinates atomic live counters, recent ring buffer, and bounded local historical summaries (StatsHistoryStore).
 */
public final class VpnStateStore {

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
        public final String ruleId;
        public final String matchedDomain;
        public final String provider;
        public final String category;
        public final String region;

        public QueryEntry(
                long timestampMs,
                String domain,
                Outcome outcome,
                boolean cacheHit,
                String ruleId,
                String matchedDomain,
                String provider,
                String category,
                String region) {
            this.timestampMs = timestampMs;
            this.domain = domain;
            this.outcome = outcome;
            this.cacheHit = cacheHit;
            this.ruleId = ruleId;
            this.matchedDomain = matchedDomain;
            this.provider = provider;
            this.category = category;
            this.region = region;
        }

        public boolean isBlocked() {
            return outcome == Outcome.BLOCKED;
        }
    }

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
        /** Raw queries that the effective policy had to answer with a rule block (direct, custom or CNAME). */
        public final long ruleBlockAttempts;
        /** Of those, the queries whose block response was written to the local TUN. */
        public final long ruleBlockWrites;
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
                long ruleBlockAttempts,
                long ruleBlockWrites,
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
            this.ruleBlockAttempts = ruleBlockAttempts;
            this.ruleBlockWrites = ruleBlockWrites;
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
    private static final int FLUSH_BATCH_THRESHOLD = 20;
    private static final String PREFS_STATS = "adshield_stats_prefs";
    private static final String KEY_LOGGING_ENABLED = "logging_enabled";

    private static final class Holder {
        static final VpnStateStore INSTANCE = new VpnStateStore();
    }

    private final Handler mainHandler = createMainHandlerOrNull();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong pausedUntilMs = new AtomicLong(0L);
    private final AtomicBoolean loggingEnabled = new AtomicBoolean(true);
    private volatile String lastError = "";

    private final Object stateLock = new Object();
    private final Object ioLock = new Object();
    private final StatsHistoryStore historyStore = new StatsHistoryStore();
    private final java.util.concurrent.ExecutorService flushExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AdShield-StatsFlush");
                t.setDaemon(true);
                return t;
            });
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private static final int MAX_CONSECUTIVE_FLUSH_FAILURES = 3;
    private boolean storageInitialized = false;
    private int pendingWritesSinceFlush = 0;
    private int consecutiveFlushFailures = 0;

    private long blockedCount = 0L;
    private long allowedCount = 0L;
    private long failedCount = 0L;
    private long pausedCount = 0L;
    private long rawBlockedCount = 0L;
    private long rawAllowedCount = 0L;
    private long rawFailedCount = 0L;
    private long rawPausedCount = 0L;
    private long cacheHitCount = 0L;
    private long ruleBlockAttemptCount = 0L;
    private long ruleBlockWriteCount = 0L;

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

    public void ensureStorageInitialized(Context context) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        synchronized (stateLock) {
            if (storageInitialized) return;
            SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_STATS, Context.MODE_PRIVATE);
            loggingEnabled.set(prefs.getBoolean(KEY_LOGGING_ENABLED, true));
            historyStore.attachStorageDir(appCtx.getFilesDir());
            storageInitialized = true;
        }
    }

    // For JVM tests without Android Context
    public void attachStorageDirForTest(File dir) {
        synchronized (ioLock) {
            synchronized (stateLock) {
                historyStore.attachStorageDir(dir);
                storageInitialized = true;
            }
        }
    }

    public boolean isLoggingEnabled() {
        return loggingEnabled.get();
    }

    public void setLoggingEnabled(Context context, boolean enabled) {
        loggingEnabled.set(enabled);
        if (context != null) {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_STATS, Context.MODE_PRIVATE);
            prefs.edit().putBoolean(KEY_LOGGING_ENABLED, enabled).apply();
        }
        notifyNow();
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

    public void setLastError(String message) {
        this.lastError = (message != null) ? message : "";
        notifyNow();
    }

    public void clearLastError() {
        this.lastError = "";
    }

    public String getLastError() {
        return lastError;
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

    public static final String NO_SAMPLE = "—";

    public static String formatBlockRate(long blocked, long allowed) {
        long total = blocked + allowed;
        if (total <= 0L) {
            return NO_SAMPLE;
        }
        if (blocked <= 0L) {
            return "0%";
        }
        double pct = (blocked * 100.0) / total;
        if (pct < 10.0) {
            return String.format(Locale.US, "%.1f%%", pct);
        }
        return Math.round(pct) + "%";
    }

    /**
     * Rule block execution rate = writes / attempts. Rounds down so any failure stays below 100%.
     */
    public static String formatRuleExecutionRate(long writes, long attempts) {
        if (attempts <= 0L || writes < 0L || writes > attempts) {
            return NO_SAMPLE;
        }
        if (writes == attempts) {
            return "100%";
        }
        long tenths = (writes * 1000L) / attempts;
        return (tenths / 10L) + "." + (tenths % 10L) + "%";
    }

    /**
     * Records the final delivery of one decision. A session closed before or during the write is a
     * cancellation and records nothing; otherwise a failed write becomes FAILED, and a rule block decision
     * counts once as a rule block attempt.
     */
    public void recordDelivery(
            String domain,
            Outcome decided,
            BlocklistEngine.MatchResult match,
            boolean cacheHit,
            boolean wrote,
            boolean sessionAlive) {
        if (domain == null || decided == null || (!wrote && !sessionAlive)) return;
        boolean ruleBlock = decided == Outcome.BLOCKED;
        recordQuery(domain, wrote ? decided : Outcome.FAILED, (wrote && ruleBlock) ? match : null,
                wrote && cacheHit, ruleBlock, System.currentTimeMillis(), TimeZone.getDefault());
    }

    public void recordQuery(String domain, Outcome outcome) {
        recordQuery(domain, outcome, null, false, System.currentTimeMillis(), TimeZone.getDefault());
    }

    public void recordQuery(String domain, Outcome outcome, boolean cacheHit, long nowMs) {
        recordQuery(domain, outcome, null, cacheHit, nowMs, TimeZone.getDefault());
    }

    public void recordQuery(String domain, Outcome outcome, BlocklistEngine.MatchResult match, boolean cacheHit) {
        recordQuery(domain, outcome, match, cacheHit, System.currentTimeMillis(), TimeZone.getDefault());
    }

    /**
     * Records a DNS lookup atomically with raw & 1.5s burst-dedup counters plus bounded historical summaries.
     */
    public void recordQuery(
            String domain,
            Outcome outcome,
            BlocklistEngine.MatchResult match,
            boolean cacheHit,
            long nowMs,
            TimeZone tz) {
        recordQuery(domain, outcome, match, cacheHit, false, nowMs, tz);
    }

    /** {@code ruleBlockAttempt} marks a rule block decision; its write succeeded iff outcome is BLOCKED. */
    public void recordQuery(
            String domain,
            Outcome outcome,
            BlocklistEngine.MatchResult match,
            boolean cacheHit,
            boolean ruleBlockAttempt,
            long nowMs,
            TimeZone tz) {
        if (outcome == null || !loggingEnabled.get()) return;
        String safeDomain = (domain != null && !domain.isEmpty()) ? domain : "(unknown)";
        String dedupKey = outcome.ordinal() + ":" + safeDomain;
        TimeZone effectiveTz = (tz != null) ? tz : TimeZone.getDefault();

        String ruleId = (match != null && match.blocked) ? match.ruleId : "";
        String matchedDom = (match != null && match.blocked) ? match.matchedDomain : "";
        String provider = (match != null && match.blocked) ? match.provider : "";
        String category = (match != null && match.blocked) ? match.category : "";
        String region = (match != null && match.blocked) ? match.region : "";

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
            historyStore.recordRaw(nowMs, outcome, cacheHit, effectiveTz);
            if (ruleBlockAttempt) {
                boolean written = outcome == Outcome.BLOCKED;
                ruleBlockAttemptCount++;
                if (written) ruleBlockWriteCount++;
                historyStore.recordRuleBlock(nowMs, written, effectiveTz);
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
                recentQueries.addFirst(new QueryEntry(
                        nowMs, safeDomain, outcome, cacheHit, ruleId, matchedDom, provider, category, region));
                while (recentQueries.size() > MAX_LOG_ENTRIES) {
                    recentQueries.removeLast();
                }
                historyStore.recordDedupEvent(nowMs, outcome, safeDomain, ruleId, provider, category, effectiveTz);
                recordedDedupEvent = true;
                pendingWritesSinceFlush++;
                if (pendingWritesSinceFlush >= FLUSH_BATCH_THRESHOLD) {
                    pendingWritesSinceFlush = 0;
                    flushHistoryAsync();
                }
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
                    ruleBlockAttemptCount,
                    ruleBlockWriteCount,
                    new ArrayList<>(recentQueries));
        }
    }

    public StatsHistoryStore.WindowSummary getWindowSummary(StatsHistoryStore.Range range) {
        return getWindowSummary(range, System.currentTimeMillis(), TimeZone.getDefault());
    }

    public StatsHistoryStore.WindowSummary getWindowSummary(
            StatsHistoryStore.Range range, long nowMs, TimeZone tz) {
        synchronized (stateLock) {
            return historyStore.buildSummary(range, nowMs, tz != null ? tz : TimeZone.getDefault());
        }
    }

    public void flushHistoryAsync() {
        if (flushScheduled.compareAndSet(false, true)) {
            flushExecutor.execute(() -> {
                flushScheduled.set(false);
                boolean ok = flushHistoryNow();
                // Bounded single retry when transient I/O failed and state is still dirty (never unbounded spin)
                if (!ok) {
                    boolean shouldRetry;
                    synchronized (stateLock) {
                        shouldRetry = historyStore.isDirty()
                                && consecutiveFlushFailures > 0
                                && consecutiveFlushFailures < MAX_CONSECUTIVE_FLUSH_FAILURES;
                    }
                    if (shouldRetry) {
                        flushHistoryNow();
                    }
                }
            });
        }
    }

    /** Captures and commits in disk order. Only the in-memory steps hold stateLock. */
    public boolean flushHistoryNow() {
        synchronized (ioLock) {
            StatsHistoryStore.PersistedSnapshot snap;
            synchronized (stateLock) {
                snap = historyStore.captureSnapshotForDisk();
                pendingWritesSinceFlush = 0;
            }
            if (snap == null) return true;

            boolean written = StatsHistoryStore.writeSnapshotToDisk(snap, historyStore::getClearEpoch);
            synchronized (stateLock) {
                if (written) {
                    historyStore.markFlushedIfUnchanged(snap.mutationSeq);
                    consecutiveFlushFailures = 0;
                } else if (historyStore.getClearEpoch() == snap.clearEpoch) {
                    consecutiveFlushFailures++;
                }
                return written;
            }
        }
    }

    public boolean isHistoryDirty() {
        synchronized (stateLock) {
            return historyStore.isDirty();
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
            ruleBlockAttemptCount = 0L;
            ruleBlockWriteCount = 0L;
            pendingWritesSinceFlush = 0;
            consecutiveFlushFailures = 0;
            historyStore.clearInMemoryAndAdvanceEpoch();
        }
        flushHistoryAsync();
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
