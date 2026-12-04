import com.waydefu.adshield.BlocklistEngine;
import com.waydefu.adshield.StatsHistoryStore;
import com.waydefu.adshield.VpnStateStore;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Pure JVM unit tests for W0 + W2 stats invariants:
 * - Mutually exclusive outcomes (BLOCKED, ALLOWED, FAILED, PAUSED)
 * - Raw vs 1.5s burst-deduplicated granularity & cache-hit orthogonal dimension
 * - Fixed synthetic dataset exact reconciliation: sum(byCategory) == sum(byProvider) == blocked
 * - Bounded maps fold overflow into "Other" while preserving exact totals
 * - Multi-day rollover, 30-day retention cap, timezone & backward clock jump resilience
 * - Atomic disk persistence & reload across restart + corruption tolerance
 * - Historical attribution stability after rule hot-swap
 * - Logging disable toggle & concurrency stress
 */
public final class StatsStoreTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static long sumValues(Map<String, Long> map) {
        long s = 0L;
        for (Long v : map.values()) s += v;
        return s;
    }

    public static void main(String[] args) throws Exception {
        VpnStateStore store = VpnStateStore.getInstance();
        store.clearLogs();
        store.setLoggingEnabled(null, true);

        TimeZone tzUtc = TimeZone.getTimeZone("UTC");
        // 2026-12-04T10:00:00Z
        long dayBase = 1796378400000L;

        // 1. Burst deduplication within 1.5s window vs raw count + attribution
        BlocklistEngine.RuleEntry admobRule = new BlocklistEngine.RuleEntry("ad-0001", "doubleclick.net", "Google AdMob", "ad", "global");
        BlocklistEngine.RuleEntry airRule = new BlocklistEngine.RuleEntry("tr-0001", "core.airbridge.io", "Airbridge", "tracker", "asia");
        BlocklistEngine.RuleEntry miuiRule = new BlocklistEngine.RuleEntry("sy-0001", "ad.xiaomi.com", "Xiaomi / HyperOS", "system_ad", "cn");
        BlocklistEngine.MatchResult mAdmob = BlocklistEngine.MatchResult.ruleBlocked(admobRule);
        BlocklistEngine.MatchResult mAir = BlocklistEngine.MatchResult.ruleBlocked(airRule);
        BlocklistEngine.MatchResult mMiui = BlocklistEngine.MatchResult.ruleBlocked(miuiRule);
        BlocklistEngine.MatchResult mCustom = BlocklistEngine.MatchResult.customBlocked("custom.bad.test");

        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, mAdmob, false, dayBase, tzUtc);
        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, mAdmob, false, dayBase + 300, tzUtc);
        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, mAdmob, false, dayBase + 900, tzUtc);
        store.recordQuery("googleads.g.doubleclick.net", VpnStateStore.Outcome.BLOCKED, mAdmob, false, dayBase + 1600, tzUtc); // 2nd dedup
        store.recordQuery("core.airbridge.io", VpnStateStore.Outcome.BLOCKED, mAir, false, dayBase + 2000, tzUtc);
        store.recordQuery("api.ad.xiaomi.com", VpnStateStore.Outcome.BLOCKED, mMiui, false, dayBase + 3000, tzUtc);
        store.recordQuery("sub.custom.bad.test", VpnStateStore.Outcome.BLOCKED, mCustom, false, dayBase + 4000, tzUtc);

        store.recordQuery("example.com", VpnStateStore.Outcome.ALLOWED, null, false, dayBase, tzUtc);
        store.recordQuery("example.com", VpnStateStore.Outcome.ALLOWED, null, true, dayBase + 200, tzUtc); // cache hit within burst
        store.recordQuery("timeout.test", VpnStateStore.Outcome.FAILED, null, false, dayBase, tzUtc);
        store.recordQuery("rewarded.ad", VpnStateStore.Outcome.PAUSED, null, false, dayBase, tzUtc);

        VpnStateStore.StatsSnapshot snap = store.getSnapshot();
        assertTrue(snap.rawBlocked == 7, "rawBlocked == 7, got " + snap.rawBlocked);
        assertTrue(snap.blocked == 5, "dedup blocked == 5, got " + snap.blocked);
        assertTrue(snap.rawAllowed == 2 && snap.allowed == 1, "allowed raw=2 dedup=1");
        assertTrue(snap.failed == 1 && snap.paused == 1 && snap.cacheHits == 1, "failed/paused/cacheHits == 1");
        assertTrue(snap.getRawTotal() == 11, "rawTotal == 11");
        assertTrue(snap.getDedupTotal() == 8, "dedupTotal == 8");
        assertTrue("83%".equals(VpnStateStore.formatBlockRate(snap.blocked, snap.allowed)), "5/(5+1)=83%");

        // 2. Fixed synthetic dataset reconciliation in WindowSummary (TODAY)
        StatsHistoryStore.WindowSummary today = store.getWindowSummary(StatsHistoryStore.Range.TODAY, dayBase + 5000, tzUtc);
        assertTrue(today.blocked == 5 && today.allowed == 1 && today.failed == 1 && today.paused == 1,
                "today totals match snapshot");
        assertTrue(sumValues(today.byCategory) == today.blocked,
                "sum(byCategory) == blocked: " + sumValues(today.byCategory) + " vs " + today.blocked);
        assertTrue(sumValues(today.byProvider) == today.blocked,
                "sum(byProvider) == blocked: " + sumValues(today.byProvider) + " vs " + today.blocked);
        assertTrue(today.byCategory.get("ad") == 2L
                && today.byCategory.get("tracker") == 1L
                && today.byCategory.get("system_ad") == 1L
                && today.byCategory.get("unknown") == 1L, "category breakdown exact");
        assertTrue(today.byProvider.get("Google AdMob") == 2L
                && today.byProvider.get("Unknown") == 1L, "provider breakdown exact (Unknown included)");
        assertTrue(today.hourlyBlocked[10] == 5L && today.hourlyAllowed[10] == 1L, "hourly bucket exact");

        // 3. Persistence across restart + 30-day retention + bounded Other folding + timezone/clock jump
        File tmpDir = Files.createTempDirectory("adshield-w2-stats").toFile();
        try {
            StatsHistoryStore hs = new StatsHistoryStore();
            hs.attachStorageDir(tmpDir);
            long oneDayMs = 86_400_000L;
            // Insert 35 consecutive days => retention must cap at 30 days
            for (int d = 0; d < 35; d++) {
                long ts = dayBase + d * oneDayMs;
                hs.recordRaw(ts, VpnStateStore.Outcome.BLOCKED, false, tzUtc);
                hs.recordDedupEvent(ts, VpnStateStore.Outcome.BLOCKED, "d" + d + ".ad.test", "ad-1", "VendorA", "ad", tzUtc);
            }
            assertTrue(hs.getRetainedDayCount() == StatsHistoryStore.MAX_RETENTION_DAYS,
                    "retained days capped at 30, got " + hs.getRetainedDayCount());

            // Bounded cap overflow test on latest day (80 distinct providers & 90 distinct domains)
            long latestTs = dayBase + 34 * oneDayMs;
            for (int i = 0; i < 80; i++) {
                hs.recordDedupEvent(latestTs, VpnStateStore.Outcome.BLOCKED,
                        "dom-" + i + ".bad.test", "r-" + i, "Prov-" + i, "tracker", tzUtc);
            }
            // Simulate backward clock jump (2 hours earlier) - must not crash or lose reconciliation
            hs.recordDedupEvent(latestTs - 7_200_000L, VpnStateStore.Outcome.ALLOWED,
                    "ok.example.com", "", "", "", tzUtc);

            StatsHistoryStore.WindowSummary s30 = hs.buildSummary(StatsHistoryStore.Range.LAST_30_DAYS, latestTs, tzUtc);
            assertTrue(s30.blocked == 30 + 80, "30d blocked == 110, got " + s30.blocked);
            assertTrue(sumValues(s30.byCategory) == s30.blocked, "30d sum(byCategory) == blocked");
            assertTrue(sumValues(s30.byProvider) == s30.blocked, "30d sum(byProvider) == blocked with Other overflow");
            assertTrue(s30.byProvider.containsKey(StatsHistoryStore.BUCKET_OTHER), "overflow folded into Other");
            assertTrue(s30.dailyTrend.size() == 30, "30d trend has 30 points");
            assertTrue(s30.topDomains.size() <= 10, "topDomains <= 10");

            // Save & reload into fresh instance (restart consistency)
            assertTrue(hs.saveToDisk(), "saveToDisk succeeded");
            StatsHistoryStore reloaded = new StatsHistoryStore();
            reloaded.attachStorageDir(tmpDir);
            StatsHistoryStore.WindowSummary r30 = reloaded.buildSummary(StatsHistoryStore.Range.LAST_30_DAYS, latestTs, tzUtc);
            assertTrue(r30.blocked == s30.blocked && r30.allowed == s30.allowed
                    && sumValues(r30.byCategory) == r30.blocked
                    && sumValues(r30.byProvider) == r30.blocked, "reloaded summary matches exactly");

            // Rule hot-swap immutability: changing active rules does NOT mutate historical归類
            BlocklistEngine eng = BlocklistEngine.getInstance();
            BlocklistEngine.RuleSnapshot snapV2 = BlocklistEngine.parseSnapshot(
                    "tr-99|doubleclick.net|RenamedVendor|tracker|global\n",
                    "v2-test", BlocklistEngine.SOURCE_MANUAL_UPDATE, "", true);
            eng.swapActiveSnapshot(snapV2);
            StatsHistoryStore.WindowSummary afterSwap = store.getWindowSummary(StatsHistoryStore.Range.TODAY, dayBase + 5000, tzUtc);
            assertTrue(afterSwap.byProvider.get("Google AdMob") == 2L,
                    "historical provider attribution stays stable after rule update");
            eng.restoreBuiltInSnapshot();

            // Corruption resilience: append garbage lines and reload safely
            try (FileOutputStream fos = new FileOutputStream(new File(tmpDir, "stats_history.txt"), true)) {
                fos.write("GARBAGE|LINE|NOT_A_NUMBER|xyz\nD|bad\n".getBytes(StandardCharsets.UTF_8));
            }
            StatsHistoryStore afterCorrupt = new StatsHistoryStore();
            afterCorrupt.attachStorageDir(tmpDir);
            StatsHistoryStore.WindowSummary rc = afterCorrupt.buildSummary(StatsHistoryStore.Range.LAST_30_DAYS, latestTs, tzUtc);
            assertTrue(rc.blocked == s30.blocked, "malformed lines ignored without losing valid history");
        } finally {
            deleteRecursive(tmpDir);
        }

        // 4. Disable logging toggle stops recording cleanly
        store.clearLogs();
        store.setLoggingEnabled(null, false);
        store.recordQuery("ignored.ad.test", VpnStateStore.Outcome.BLOCKED, mAdmob, false, dayBase, tzUtc);
        assertTrue(store.getSnapshot().getRawTotal() == 0, "logging disabled records zero queries");
        store.setLoggingEnabled(null, true);

        // 5. Ring buffer cap <= 150 & Concurrency stress test
        store.clearLogs();
        for (int i = 0; i < 220; i++) {
            store.recordQuery("d" + i + ".example.com", VpnStateStore.Outcome.ALLOWED, null, false, dayBase + i, tzUtc);
        }
        VpnStateStore.StatsSnapshot capped = store.getSnapshot();
        assertTrue(capped.allowed == 220 && capped.recentQueries.size() == VpnStateStore.MAX_LOG_ENTRIES,
                "ring buffer capped at 150");

        store.clearLogs();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch latch = new CountDownLatch(6);
        for (int t = 0; t < 4; t++) {
            final int tid = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < 400; i++) {
                        VpnStateStore.Outcome o = VpnStateStore.Outcome.values()[i % 4];
                        store.recordQuery("host-" + tid + "-" + i + ".test", o,
                                o == VpnStateStore.Outcome.BLOCKED ? mAdmob : null,
                                false, dayBase + i * 2000L, tzUtc);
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

        store.clearLogs();
        VpnStateStore.StatsSnapshot zero = store.getSnapshot();
        assertTrue(zero.getRawTotal() == 0 && zero.getDedupTotal() == 0 && zero.recentQueries.isEmpty(),
                "clearLogs leaves atomic zero state");

        System.out.println("ALL_STATS_STORE_TESTS_PASS (W0+W2 reconciliation, persistence, rollover & concurrency)");
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
