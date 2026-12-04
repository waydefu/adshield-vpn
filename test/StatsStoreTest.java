import com.waydefu.adshield.BlocklistEngine;
import com.waydefu.adshield.DnsCache;
import com.waydefu.adshield.DnsPacket;
import com.waydefu.adshield.DnsResolutionCoordinator;
import com.waydefu.adshield.StatsHistoryStore;
import com.waydefu.adshield.VpnStateStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
            assertTrue(s30.topProvidersApprox && s30.topDomainsApprox, "Other-folded window flags approx ranking");
            for (StatsHistoryStore.RankItem ri : s30.topDomains) {
                assertTrue(!StatsHistoryStore.BUCKET_OTHER.equals(ri.key), "Other bucket excluded from named Top-10");
            }

            // 3b. Over-256 KiB storage budget degradation MUST still persist within <= 256 KiB and keep reconciliation
            File bigDir = Files.createTempDirectory("adshield-w55-big").toFile();
            try {
                StatsHistoryStore big = new StatsHistoryStore();
                big.attachStorageDir(bigDir);
                String longDom = "a".repeat(200) + ".example.com";
                String longProv = "P".repeat(160);
                String longRule = "R".repeat(160);
                long expectedBlocked = 0L;
                for (int d = 0; d < 30; d++) {
                    long ts = dayBase + d * oneDayMs;
                    for (int i = 0; i < 64; i++) {
                        big.recordRaw(ts, VpnStateStore.Outcome.BLOCKED, false, tzUtc);
                        big.recordDedupEvent(ts, VpnStateStore.Outcome.BLOCKED,
                                i + "." + longDom, i + "_" + longRule, i + "_" + longProv, "ad", tzUtc);
                        expectedBlocked++;
                    }
                }
                assertTrue(big.saveToDisk(), "over-256 KiB dataset degrades gracefully instead of permanently failing");
                File savedFile = new File(bigDir, "stats_history.txt");
                assertTrue(savedFile.isFile() && savedFile.length() <= StatsHistoryStore.MAX_STORAGE_BYTES,
                        "persisted file strictly <= 256 KiB, got " + savedFile.length());
                StatsHistoryStore bigReload = new StatsHistoryStore();
                bigReload.attachStorageDir(bigDir);
                StatsHistoryStore.WindowSummary bigSum = bigReload.buildSummary(
                        StatsHistoryStore.Range.ALL_TIME, dayBase + 29 * oneDayMs, tzUtc);
                assertTrue(bigSum.blocked == expectedBlocked, "degraded reload keeps exact total blocked");
                assertTrue(sumValues(bigSum.byCategory) == bigSum.blocked
                        && sumValues(bigSum.byProvider) == bigSum.blocked,
                        "degraded reload preserves exact category & provider reconciliation");
                assertTrue(bigSum.topDomainsApprox, "degraded reload flags approximate Top-10");
            } finally {
                deleteRecursive(bigDir);
            }

            // 3c. Atomic write failure MUST keep old file intact & retain dirty state until retry succeeds
            File failDir = Files.createTempDirectory("adshield-w55-fail").toFile();
            try {
                StatsHistoryStore fs = new StatsHistoryStore();
                fs.attachStorageDir(failDir);
                fs.recordDedupEvent(dayBase, VpnStateStore.Outcome.BLOCKED, "keep.old.test", "r1", "VendorOld", "ad", tzUtc);
                assertTrue(fs.saveToDisk(), "initial valid save succeeded");
                assertTrue(!fs.isDirty(), "dirty cleared after save");

                // Simulate failure where target parent cannot create tmp file (use a file as parent via separate snapshot)
                File existingFile = new File(failDir, "stats_history.txt");
                long oldLen = existingFile.length();
                fs.recordDedupEvent(dayBase + 2000L, VpnStateStore.Outcome.BLOCKED, "new.test", "r2", "VendorNew", "ad", tzUtc);
                assertTrue(fs.isDirty(), "dirty set after mutation");

                // Point a non-empty directory at stats_history.txt.tmp so FileOutputStream(tmp) fails even as root!
                File tmpBlocker = new File(failDir, "stats_history.txt.tmp");
                assertTrue(tmpBlocker.mkdir(), "created directory blocker at .tmp");
                File innerMarker = new File(tmpBlocker, "keep");
                assertTrue(innerMarker.createNewFile(), "created inner marker");
                assertTrue(!fs.saveToDisk(), "saveToDisk returns false on tmp write failure");
                assertTrue(fs.isDirty(), "dirty MUST remain true after failed write for retry");
                assertTrue(existingFile.isFile() && existingFile.length() == oldLen,
                        "existing file MUST NOT be deleted or corrupted on write failure");
                assertTrue(innerMarker.delete() && tmpBlocker.delete(), "removed directory blocker");
                assertTrue(fs.saveToDisk(), "retry save succeeds once failure clears");
                assertTrue(!fs.isDirty(), "dirty cleared after retry success");
            } finally {
                deleteRecursive(failDir);
            }

            // 3d. Clear race: stale snapshot captured before clear() MUST NOT resurrect deleted disk file
            File raceDir = Files.createTempDirectory("adshield-w55-clearrace").toFile();
            try {
                StatsHistoryStore rs = new StatsHistoryStore();
                rs.attachStorageDir(raceDir);
                rs.recordDedupEvent(dayBase, VpnStateStore.Outcome.BLOCKED, "ghost.ad.test", "r1", "Ghost", "ad", tzUtc);
                StatsHistoryStore.PersistedSnapshot staleSnap = rs.captureSnapshotForDisk();
                assertTrue(staleSnap != null, "captured pre-clear snapshot");
                rs.clear();
                boolean resurrected = StatsHistoryStore.writeSnapshotToDisk(staleSnap, rs::getClearEpoch);
                assertTrue(!resurrected, "stale snapshot aborted after clear()");
                assertTrue(!new File(raceDir, "stats_history.txt").exists(),
                        "cleared file MUST NOT be resurrected by stale background write");
            } finally {
                deleteRecursive(raceDir);
            }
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

        // 5b. Concurrent VpnStateStore flushHistoryNow() + clearLogs() against real disk dir
        File concDir = Files.createTempDirectory("adshield-w55-concflush").toFile();
        try {
            store.attachStorageDirForTest(concDir);
            store.clearLogs();
            ExecutorService fpool = Executors.newFixedThreadPool(4);
            CountDownLatch flatch = new CountDownLatch(4);
            for (int t = 0; t < 2; t++) {
                final int tid = t;
                fpool.execute(() -> {
                    try {
                        for (int i = 0; i < 120; i++) {
                            store.recordQuery("flush-" + tid + "-" + i + ".ad.test",
                                    VpnStateStore.Outcome.BLOCKED, mAdmob, false, dayBase + i * 2000L, tzUtc);
                        }
                    } finally {
                        flatch.countDown();
                    }
                });
            }
            fpool.execute(() -> {
                try {
                    for (int i = 0; i < 30; i++) {
                        store.flushHistoryNow();
                    }
                } finally {
                    flatch.countDown();
                }
            });
            fpool.execute(() -> {
                try {
                    for (int i = 0; i < 20; i++) {
                        store.clearLogs();
                        Thread.yield();
                    }
                } finally {
                    flatch.countDown();
                }
            });
            assertTrue(flatch.await(15, TimeUnit.SECONDS), "concurrent flush/clear finished cleanly");
            fpool.shutdownNow();
            store.clearLogs();
            store.flushHistoryNow();
            assertTrue(!new File(concDir, "stats_history.txt").exists(),
                    "final clearLogs leaves zero history file on disk");
            assertTrue(!store.isHistoryDirty(), "clean state after clearLogs");
        } finally {
            deleteRecursive(concDir);
        }

        store.clearLogs();
        VpnStateStore.StatsSnapshot zero = store.getSnapshot();
        assertTrue(zero.getRawTotal() == 0 && zero.getDedupTotal() == 0 && zero.recentQueries.isEmpty(),
                "clearLogs leaves atomic zero state");

        testRuleExecutionRate(store);
        testOrderedFlushAndClear(store);

        System.out.println("ALL_STATS_STORE_TESTS_PASS (W0+W2+W5.5+W5.6+W5.7 reconciliation, off-lock persistence, degradation, rollover & concurrency)");
    }

    private static void writeName(ByteArrayOutputStream o, String domain) {
        for (String label : domain.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            o.write(b.length);
            o.write(b, 0, b.length);
        }
        o.write(0);
    }

    private static void u16(ByteArrayOutputStream o, int v) {
        o.write((v >> 8) & 0xFF);
        o.write(v & 0xFF);
    }

    private static byte[] dnsQuery(String domain) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        u16(o, 0x4242); o.write(0x01); o.write(0x00);
        u16(o, 1); u16(o, 0); u16(o, 0); u16(o, 0);
        writeName(o, domain);
        u16(o, 1); u16(o, 1);
        return o.toByteArray();
    }

    /** Answers the query with one CNAME record, or SERVFAIL when cnameTarget is null. */
    private static byte[] cnameAnswer(byte[] query, String cnameTarget) {
        int qEnd = DnsPacket.parseDnsQuestion(query).questionEndOffset;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(query[0]); o.write(query[1]);
        o.write(0x81); o.write(cnameTarget == null ? 0x82 : 0x80);
        u16(o, 1); u16(o, cnameTarget == null ? 0 : 1); u16(o, 0); u16(o, 0);
        o.write(query, 12, qEnd - 12);
        if (cnameTarget != null) {
            o.write(0xC0); o.write(0x0C);
            u16(o, DnsPacket.TYPE_CNAME); u16(o, 1);
            u16(o, 0); u16(o, 120);
            ByteArrayOutputStream rd = new ByteArrayOutputStream();
            writeName(rd, cnameTarget);
            u16(o, rd.size());
            o.write(rd.toByteArray(), 0, rd.size());
        }
        return o.toByteArray();
    }

    private static void deliver(VpnStateStore store, String domain, DnsResolutionCoordinator.Decision d,
                                boolean wrote, boolean alive) {
        store.recordDelivery(domain, d.outcome, d.match, d.cacheHit, wrote, alive);
    }

    /** W5.7 (#25): rule block execution rate contract, persistence and concurrency. */
    private static void testRuleExecutionRate(VpnStateStore store) throws Exception {
        // Formatting: no samples, ideal, floor rounding so any failure stays below 100%.
        assertTrue("—".equals(VpnStateStore.formatRuleExecutionRate(0, 0)), "0 attempts => —");
        assertTrue("100%".equals(VpnStateStore.formatRuleExecutionRate(7, 7)), "all written => 100%");
        assertTrue("0.0%".equals(VpnStateStore.formatRuleExecutionRate(0, 5)), "all failed => 0.0%");
        assertTrue("33.3%".equals(VpnStateStore.formatRuleExecutionRate(1, 3)), "1/3 => 33.3%");
        assertTrue("99.9%".equals(VpnStateStore.formatRuleExecutionRate(9999, 10000)), "99.99% never shows 100%");
        assertTrue("99.9%".equals(VpnStateStore.formatRuleExecutionRate(999_999_999L, 1_000_000_000L)),
                "one failure in 1e9 still below 100%");
        assertTrue("—".equals(VpnStateStore.formatRuleExecutionRate(3, 2)), "inconsistent counts => —");
        assertTrue("—".equals(VpnStateStore.formatBlockRate(0, 0)), "DNS block ratio without samples => —");

        // Real coordinator decisions: direct rule, custom blacklist, CNAME, whitelist, pause, upstream failure.
        BlocklistEngine.MatchResult direct = BlocklistEngine.MatchResult.ruleBlocked(
                new BlocklistEngine.RuleEntry("ad-9001", "ads.direct.test", "Direct Ads", "ad", "global"));
        BlocklistEngine.MatchResult cname = BlocklistEngine.MatchResult.ruleBlocked(
                new BlocklistEngine.RuleEntry("tr-9001", "cloak.tracker.test", "Cloak", "tracker", "global"));
        BlocklistEngine.MatchResult custom = BlocklistEngine.MatchResult.customBlocked("custom.block.test");
        AtomicBoolean paused = new AtomicBoolean(false);
        DnsResolutionCoordinator coord = new DnsResolutionCoordinator(
                new DnsCache(),
                paused::get,
                d -> d.equals("ads.direct.test") ? direct
                        : d.equals("custom.block.test") ? custom
                        : d.equals("cloak.tracker.test") ? cname
                        : BlocklistEngine.MatchResult.allowed(),
                d -> d.equals("white.cloaked.test"),
                q -> {
                    String name = DnsPacket.parseDnsQuestion(q).domain;
                    if (name.equals("broken.upstream.test")) return null;
                    return cnameAnswer(q, name.endsWith("cloaked.test") ? "cloak.tracker.test" : "plain.target.test");
                },
                () -> {},
                () -> 5_000_000L,
                1000L);

        store.clearLogs();
        store.setLoggingEnabled(null, true);
        VpnStateStore.StatsSnapshot empty = store.getSnapshot();
        assertTrue(empty.ruleBlockAttempts == 0 && empty.ruleBlockWrites == 0, "0 samples after clear");

        DnsResolutionCoordinator.Decision dDirect = coord.tryFastPath(dnsQuery("ads.direct.test"), "ads.direct.test", null);
        DnsResolutionCoordinator.Decision dCustom = coord.tryFastPath(dnsQuery("custom.block.test"), "custom.block.test", null);
        DnsResolutionCoordinator.Decision dCname = coord.resolveUpstream(dnsQuery("shop.cloaked.test"), "shop.cloaked.test", null);
        DnsResolutionCoordinator.Decision dWhite = coord.resolveUpstream(dnsQuery("white.cloaked.test"), "white.cloaked.test", null);
        DnsResolutionCoordinator.Decision dAllowed = coord.resolveUpstream(dnsQuery("news.test"), "news.test", null);
        DnsResolutionCoordinator.Decision dFailed = coord.resolveUpstream(dnsQuery("broken.upstream.test"), "broken.upstream.test", null);
        paused.set(true);
        assertTrue(coord.tryFastPath(dnsQuery("ads.direct.test"), "ads.direct.test", null) == null,
                "pause skips the rule fast path");
        DnsResolutionCoordinator.Decision dPaused = coord.resolveUpstream(dnsQuery("ads.direct.test"), "ads.direct.test", null);
        paused.set(false);
        assertTrue(dDirect.outcome == VpnStateStore.Outcome.BLOCKED && dCustom.outcome == VpnStateStore.Outcome.BLOCKED
                && dCname.outcome == VpnStateStore.Outcome.BLOCKED && dCname.match == cname, "rule block decisions");
        assertTrue(dWhite.outcome == VpnStateStore.Outcome.ALLOWED && dAllowed.outcome == VpnStateStore.Outcome.ALLOWED
                && dFailed.outcome == VpnStateStore.Outcome.FAILED && dPaused.outcome == VpnStateStore.Outcome.PAUSED,
                "whitelist / allow / upstream error / pause are not rule blocks");

        deliver(store, "ads.direct.test", dDirect, true, true);       // success
        deliver(store, "ads.direct.test", dDirect, true, true);       // same burst: raw +1, dedup unchanged
        deliver(store, "custom.block.test", dCustom, true, true);     // success
        deliver(store, "shop.cloaked.test", dCname, true, true);      // CNAME success
        deliver(store, "ads.direct.test", dDirect, false, true);      // TUN write failed while session alive
        deliver(store, "shop.cloaked.test", dCname, false, true);     // CNAME write failed
        deliver(store, "ads.direct.test", dDirect, false, false);     // session closed: cancelled, not counted
        deliver(store, "white.cloaked.test", dWhite, true, true);
        deliver(store, "news.test", dAllowed, false, true);           // allowed write failure: FAILED, not a rule block
        deliver(store, "broken.upstream.test", dFailed, true, true);
        deliver(store, "ads.direct.test", dPaused, true, true);
        deliver(null, dDirect);

        VpnStateStore.StatsSnapshot s = store.getSnapshot();
        assertTrue(s.ruleBlockAttempts == 6, "attempts include failures, exclude cancel/allow/pause; got " + s.ruleBlockAttempts);
        assertTrue(s.ruleBlockWrites == 4, "writes only count successful TUN writes; got " + s.ruleBlockWrites);
        assertTrue(s.ruleBlockWrites == s.rawBlocked, "every raw BLOCKED is a written rule block");
        assertTrue(s.rawFailed == 4 && s.rawPaused == 1 && s.rawAllowed == 1, "outcomes stay mutually exclusive");
        assertTrue(s.blocked == 3, "dedup blocked counts unique bursts only; got " + s.blocked);
        assertTrue("66.6%".equals(VpnStateStore.formatRuleExecutionRate(s.ruleBlockWrites, s.ruleBlockAttempts)),
                "4/6 => 66.6% (floor)");

        // Logging disabled: no attempt or write recorded.
        store.setLoggingEnabled(null, false);
        deliver(store, "ads.direct.test", dDirect, false, true);
        store.setLoggingEnabled(null, true);
        assertTrue(store.getSnapshot().ruleBlockAttempts == 6, "disabled logging records no attempts");

        // Concurrent deliveries keep attempts == writes + failures exactly.
        store.clearLogs();
        int threads = 8, per = 2000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    go.await();
                    for (int i = 0; i < per; i++) {
                        deliver(store, "c" + id + ".ads.direct.test", dDirect, i % 10 != 0, true);
                        deliver(store, "c" + id + ".news.test", dAllowed, true, true);
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
        }
        go.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS), "concurrent deliveries finished");
        pool.shutdown();
        VpnStateStore.StatsSnapshot cs = store.getSnapshot();
        long expectedWrites = (long) threads * (per - per / 10);
        assertTrue(cs.ruleBlockAttempts == (long) threads * per && cs.ruleBlockWrites == expectedWrites,
                "concurrent conservation: " + cs.ruleBlockAttempts + "/" + cs.ruleBlockWrites);
        assertTrue(cs.ruleBlockAttempts - cs.ruleBlockWrites == cs.rawFailed, "failures == attempts - writes");

        // History: day aggregation, ranges sum counts (never average percentages), persistence and legacy files.
        TimeZone utc = TimeZone.getTimeZone("UTC");
        long day = 1796378400000L; // 2026-12-04T10:00:00Z
        long dayMs = 86_400_000L;
        File dir = Files.createTempDirectory("adshield-w57").toFile();
        try {
            StatsHistoryStore hs = new StatsHistoryStore();
            hs.attachStorageDir(dir);
            for (int i = 0; i < 10; i++) hs.recordRuleBlock(day - 3 * dayMs, true, utc);         // 3 days ago 10/10
            for (int i = 0; i < 2; i++) hs.recordRuleBlock(day, i == 0, utc);                     // today 1/2
            hs.recordRuleBlock(day - 20 * dayMs, false, utc);                                     // 20 days ago 0/1
            StatsHistoryStore.WindowSummary today = hs.buildSummary(StatsHistoryStore.Range.TODAY, day, utc);
            StatsHistoryStore.WindowSummary week = hs.buildSummary(StatsHistoryStore.Range.LAST_7_DAYS, day, utc);
            StatsHistoryStore.WindowSummary month = hs.buildSummary(StatsHistoryStore.Range.LAST_30_DAYS, day, utc);
            assertTrue(today.ruleBlockAttempts == 2 && today.ruleBlockWrites == 1, "today 1/2");
            assertTrue(week.ruleBlockAttempts == 12 && week.ruleBlockWrites == 11, "7d sums counts: 11/12");
            assertTrue(month.ruleBlockAttempts == 13 && month.ruleBlockWrites == 11, "30d sums counts: 11/13");
            assertTrue("91.6%".equals(VpnStateStore.formatRuleExecutionRate(week.ruleBlockWrites, week.ruleBlockAttempts)),
                    "aggregate before dividing (not mean of 50% and 100%)");
            StatsHistoryStore.WindowSummary nextDay = hs.buildSummary(StatsHistoryStore.Range.TODAY, day + dayMs, utc);
            assertTrue(nextDay.ruleBlockAttempts == 0, "day rollover starts a new bucket");

            assertTrue(hs.saveToDisk(), "save with rule execution lines");
            StatsHistoryStore reloaded = new StatsHistoryStore();
            reloaded.attachStorageDir(dir);
            StatsHistoryStore.WindowSummary r = reloaded.buildSummary(StatsHistoryStore.Range.ALL_TIME, day, utc);
            assertTrue(r.ruleBlockAttempts == 13 && r.ruleBlockWrites == 11, "restart keeps attempts/writes");
            assertTrue(new File(dir, "stats_history.txt").length() <= StatsHistoryStore.MAX_STORAGE_BYTES, "within 256 KiB");

            // Legacy V1 file (pre-W5.7): blocked history but no X lines => no samples, never inferred from blocked.
            File legacyDir = new File(dir, "legacy");
            assertTrue(legacyDir.mkdir(), "legacy dir");
            String legacy = "ADSHIELD_STATS_V1\n"
                    + "D|2026-12-04|40|10|0|0|55|12|0|0|3\n"
                    + "C|2026-12-04|ad|40\n"
                    + "X|2026-12-03|5|9\n"      // writes > attempts: rejected
                    + "X|2026-12-02|-1|0\n";    // negative: rejected
            Files.write(new File(legacyDir, "stats_history.txt").toPath(), legacy.getBytes(StandardCharsets.UTF_8));
            StatsHistoryStore old = new StatsHistoryStore();
            old.attachStorageDir(legacyDir);
            StatsHistoryStore.WindowSummary ls = old.buildSummary(StatsHistoryStore.Range.ALL_TIME, day, utc);
            assertTrue(ls.blocked == 40 && ls.ruleBlockAttempts == 0 && ls.ruleBlockWrites == 0,
                    "legacy history reads blocked but has no rule execution samples");
            assertTrue("—".equals(VpnStateStore.formatRuleExecutionRate(ls.ruleBlockWrites, ls.ruleBlockAttempts)),
                    "legacy window shows —, not 100%");

            // Write failure keeps the counters dirty; retry commits them.
            hs.recordRuleBlock(day, true, utc);
            File blocker = new File(dir, "stats_history.txt.tmp");
            assertTrue(blocker.mkdir() && new File(blocker, "x").createNewFile(), "tmp blocker");
            assertTrue(!hs.saveToDisk() && hs.isDirty(), "failed write keeps state dirty");
            deleteRecursive(blocker);
            assertTrue(hs.saveToDisk(), "retry saves");
            StatsHistoryStore again = new StatsHistoryStore();
            again.attachStorageDir(dir);
            assertTrue(again.buildSummary(StatsHistoryStore.Range.ALL_TIME, day, utc).ruleBlockAttempts == 14,
                    "retried write persisted the new attempt");

            // Clear removes the metric from memory and disk.
            hs.clear();
            StatsHistoryStore cleared = new StatsHistoryStore();
            cleared.attachStorageDir(dir);
            assertTrue(cleared.buildSummary(StatsHistoryStore.Range.ALL_TIME, day, utc).ruleBlockAttempts == 0,
                    "clear removes persisted rule execution counts");
        } finally {
            deleteRecursive(dir);
        }

        store.clearLogs();
        VpnStateStore.StatsSnapshot z = store.getSnapshot();
        assertTrue(z.ruleBlockAttempts == 0 && z.ruleBlockWrites == 0, "clearLogs resets rule execution counters");
    }

    private static void deliver(String domain, DnsResolutionCoordinator.Decision d) {
        VpnStateStore.getInstance().recordDelivery(domain, d.outcome, d.match, d.cacheHit, true, true);
    }

    private static void testOrderedFlushAndClear(VpnStateStore store) throws Exception {
        Field field = VpnStateStore.class.getDeclaredField("ioLock");
        field.setAccessible(true);
        Object ioLock = field.get(store);
        File dir = Files.createTempDirectory("adshield-w56-order").toFile();
        try {
            store.attachStorageDirForTest(dir);
            store.clearLogs();
            store.flushHistoryNow();
            store.recordQuery("a.test", VpnStateStore.Outcome.ALLOWED);
            FutureTask<Boolean> waitingFlush = new FutureTask<>(store::flushHistoryNow);
            Thread writer = new Thread(waitingFlush);
            synchronized (ioLock) {
                writer.start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (writer.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1);
                assertTrue(writer.getState() == Thread.State.BLOCKED, "A is waiting for disk ownership");
                store.recordQuery("b.test", VpnStateStore.Outcome.ALLOWED);
                assertTrue(store.flushHistoryNow(), "B committed while A was waiting");
            }
            assertTrue(waitingFlush.get(5, TimeUnit.SECONDS), "A finished");
            assertTrue(diskAllowed(dir) == 2 && !store.isHistoryDirty(), "older writer must preserve committed B");

            FutureTask<Void> clear = new FutureTask<>(store::clearLogs, null);
            synchronized (ioLock) {
                new Thread(clear).start();
                clear.get(5, TimeUnit.SECONDS); // UI clear must return while another thread holds the disk lock.
                store.recordQuery("c.test", VpnStateStore.Outcome.ALLOWED);
                assertTrue(store.flushHistoryNow(), "C committed before the queued async flush could run");
            }
            assertTrue(store.flushHistoryNow() && diskAllowed(dir) == 1 && !store.isHistoryDirty(),
                    "no delayed clear deletes records written after it");

            File blocker = new File(dir, "stats_history.txt.tmp");
            assertTrue(blocker.mkdir() && new File(blocker, "child").createNewFile(), "clear failure fixture");
            store.clearLogs();
            assertTrue(!store.flushHistoryNow() && store.isHistoryDirty(), "failed clear remains pending");
            deleteRecursive(blocker);
            assertTrue(store.flushHistoryNow() && diskAllowed(dir) == 0 && !store.isHistoryDirty(), "clear retry commits");
        } finally {
            deleteRecursive(dir);
        }
    }

    private static long diskAllowed(File dir) {
        StatsHistoryStore disk = new StatsHistoryStore();
        disk.attachStorageDir(dir);
        return disk.buildSummary(StatsHistoryStore.Range.ALL_TIME, System.currentTimeMillis(), TimeZone.getDefault()).allowed;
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
