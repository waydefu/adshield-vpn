import com.waydefu.adshield.VpnStateStore;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Pure JVM unit tests for W0 stats invariants:
 * - Mutually exclusive outcomes (BLOCKED, ALLOWED, FAILED, PAUSED)
 * - Raw vs 1.5s burst-deduplicated granularity
 * - Cache hit orthogonal dimension (never double-counts total)
 * - Denominator exclusion for FAILED and PAUSED
 * - Concurrency safety across recordQuery / clearLogs / getSnapshot
 */
public final class StatsStoreTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        VpnStateStore store = VpnStateStore.getInstance();
        store.clearLogs();

        // 1. Burst deduplication within 1.5s window vs raw count
        long t0 = 1_000_000L;
        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, false, t0);
        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, false, t0 + 300);
        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, false, t0 + 900);
        // Outside window => new dedup event
        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, false, t0 + 1600);

        store.recordQuery("example.com", VpnStateStore.Outcome.ALLOWED, false, t0);
        store.recordQuery("example.com", VpnStateStore.Outcome.ALLOWED, true, t0 + 200); // cache hit within burst
        store.recordQuery("timeout.test", VpnStateStore.Outcome.FAILED, false, t0);
        store.recordQuery("rewarded.ad", VpnStateStore.Outcome.PAUSED, false, t0);

        VpnStateStore.StatsSnapshot snap = store.getSnapshot();
        assertTrue(snap.rawBlocked == 4, "rawBlocked == 4, got " + snap.rawBlocked);
        assertTrue(snap.blocked == 2, "dedup blocked == 2, got " + snap.blocked);
        assertTrue(snap.rawAllowed == 2, "rawAllowed == 2, got " + snap.rawAllowed);
        assertTrue(snap.allowed == 1, "dedup allowed == 1, got " + snap.allowed);
        assertTrue(snap.failed == 1 && snap.rawFailed == 1, "failed == 1");
        assertTrue(snap.paused == 1 && snap.rawPaused == 1, "paused == 1");
        assertTrue(snap.cacheHits == 1, "cacheHits == 1 (orthogonal, not double-counted)");
        assertTrue(snap.getRawTotal() == 8, "rawTotal == 8, got " + snap.getRawTotal());
        assertTrue(snap.getDedupTotal() == 5, "dedupTotal == 5, got " + snap.getDedupTotal());
        assertTrue(snap.recentQueries.size() == 5, "recentQueries == 5, got " + snap.recentQueries.size());

        // 2. Ratio excludes FAILED and PAUSED: 2 / (2 + 1) = 67%
        String rate = VpnStateStore.formatBlockRate(snap.blocked, snap.allowed);
        assertTrue("67%".equals(rate), "Expected 67%, got " + rate);
        assertTrue("0%".equals(VpnStateStore.formatBlockRate(0, 0)), "zero denom => 0%");

        // 3. Ring buffer cap <= MAX_LOG_ENTRIES (150)
        store.clearLogs();
        for (int i = 0; i < 220; i++) {
            store.recordQuery("d" + i + ".example.com", VpnStateStore.Outcome.ALLOWED, false, t0 + i);
        }
        VpnStateStore.StatsSnapshot capped = store.getSnapshot();
        assertTrue(capped.allowed == 220, "allowed == 220");
        assertTrue(capped.recentQueries.size() == VpnStateStore.MAX_LOG_ENTRIES,
                "ring buffer capped at 150, got " + capped.recentQueries.size());

        // 4. Concurrency stress test: concurrent writers + clearLogs + snapshot invariant checks
        store.clearLogs();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch latch = new CountDownLatch(6);
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < 400; i++) {
                        VpnStateStore.Outcome o = VpnStateStore.Outcome.values()[i % 4];
                        store.recordQuery("host-" + tid + "-" + i + ".test", o, false, t0 + i * 2000L);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        pool.execute(() -> {
            try {
                for (int i = 0; i < 40; i++) {
                    store.clearLogs();
                    Thread.yield();
                }
            } finally {
                latch.countDown();
            }
        });
        pool.execute(() -> {
            try {
                for (int i = 0; i < 200; i++) {
                    VpnStateStore.StatsSnapshot s = store.getSnapshot();
                    assertTrue(s.getRawTotal() >= s.getDedupTotal(), "rawTotal >= dedupTotal");
                    assertTrue(s.recentQueries.size() <= VpnStateStore.MAX_LOG_ENTRIES, "size <= 150");
                    assertTrue(s.recentQueries.size() <= s.getDedupTotal(), "recentQueries <= dedupTotal");
                }
            } finally {
                latch.countDown();
            }
        });
        assertTrue(latch.await(15, TimeUnit.SECONDS), "concurrency stress finished in time");
        pool.shutdownNow();

        // Final clearLeaves clean zero state
        store.clearLogs();
        VpnStateStore.StatsSnapshot zero = store.getSnapshot();
        assertTrue(zero.getRawTotal() == 0 && zero.getDedupTotal() == 0 && zero.recentQueries.isEmpty(),
                "clearLogs leaves atomic zero state");

        System.out.println("ALL_STATS_STORE_TESTS_PASS");
    }
}
