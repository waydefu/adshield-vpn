package com.waydefu.adshield;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Lightweight, strictly bounded, atomic flat-file statistics & historical summary store.
 * Zero SQLite/external libs. Guarantees exact reconciliation:
 *   sum(byCategory.values()) == blocked
 *   sum(byProvider.values()) == blocked
 *   sum(byDomain.values())   == blocked
 * under every window (TODAY, LAST_7_DAYS, LAST_30_DAYS, ALL_TIME).
 */
public final class StatsHistoryStore {

    public static final int MAX_RETENTION_DAYS = 30;
    public static final int MAX_PROVIDERS_PER_DAY = 48;
    public static final int MAX_DOMAINS_PER_DAY = 64;
    public static final int MAX_RULES_PER_DAY = 64;
    public static final int MAX_STORAGE_BYTES = 256 * 1024;
    public static final String BUCKET_OTHER = "Other";
    private static final String FILE_NAME = "stats_history.txt";

    public enum Range {
        TODAY,
        LAST_7_DAYS,
        LAST_30_DAYS,
        /** All locally retained history (strictly bounded to MAX_RETENTION_DAYS = 30 days, not lifetime). */
        ALL_TIME
    }

    public static final class PersistedSnapshot {
        public final File targetFile;
        public final long mutationSeq;
        public final long clearEpoch;
        final List<DayBucket> dayCopies;

        PersistedSnapshot(File targetFile, long mutationSeq, long clearEpoch, List<DayBucket> dayCopies) {
            this.targetFile = targetFile;
            this.mutationSeq = mutationSeq;
            this.clearEpoch = clearEpoch;
            this.dayCopies = dayCopies;
        }
    }

    public static final class RankItem {
        public final String key;
        public final long count;

        public RankItem(String key, long count) {
            this.key = key;
            this.count = count;
        }
    }

    public static final class DayTrendPoint {
        public final String dayKey;
        public final long blocked;
        public final long allowed;
        public final long failed;

        public DayTrendPoint(String dayKey, long blocked, long allowed, long failed) {
            this.dayKey = dayKey;
            this.blocked = blocked;
            this.allowed = allowed;
            this.failed = failed;
        }
    }

    public static final class WindowSummary {
        public final Range range;
        public final long blocked;
        public final long allowed;
        public final long failed;
        public final long paused;
        public final long rawTotal;
        public final long cacheHits;
        /** Rule block execution counts; zero in days written before W5.7 (never inferred from blocked). */
        public final long ruleBlockAttempts;
        public final long ruleBlockWrites;
        public final Map<String, Long> byCategory;
        public final Map<String, Long> byProvider;
        public final List<RankItem> topDomains;
        public final List<RankItem> topProviders;
        public final List<RankItem> topRules;
        public final boolean topDomainsApprox;
        public final boolean topProvidersApprox;
        public final boolean topRulesApprox;
        public final long[] hourlyBlocked;
        public final long[] hourlyAllowed;
        public final List<DayTrendPoint> dailyTrend;

        public WindowSummary(
                Range range,
                long blocked,
                long allowed,
                long failed,
                long paused,
                long rawTotal,
                long cacheHits,
                long ruleBlockAttempts,
                long ruleBlockWrites,
                Map<String, Long> byCategory,
                Map<String, Long> byProvider,
                List<RankItem> topDomains,
                List<RankItem> topProviders,
                List<RankItem> topRules,
                boolean topDomainsApprox,
                boolean topProvidersApprox,
                boolean topRulesApprox,
                long[] hourlyBlocked,
                long[] hourlyAllowed,
                List<DayTrendPoint> dailyTrend) {
            this.range = range;
            this.blocked = blocked;
            this.allowed = allowed;
            this.failed = failed;
            this.paused = paused;
            this.rawTotal = rawTotal;
            this.cacheHits = cacheHits;
            this.ruleBlockAttempts = ruleBlockAttempts;
            this.ruleBlockWrites = ruleBlockWrites;
            this.byCategory = byCategory;
            this.byProvider = byProvider;
            this.topDomains = topDomains;
            this.topProviders = topProviders;
            this.topRules = topRules;
            this.topDomainsApprox = topDomainsApprox;
            this.topProvidersApprox = topProvidersApprox;
            this.topRulesApprox = topRulesApprox;
            this.hourlyBlocked = hourlyBlocked;
            this.hourlyAllowed = hourlyAllowed;
            this.dailyTrend = dailyTrend;
        }
    }

    static final class DayBucket {
        final String dayKey; // yyyy-MM-dd
        long blocked;
        long allowed;
        long failed;
        long paused;
        long rawBlocked;
        long rawAllowed;
        long rawFailed;
        long rawPaused;
        long cacheHits;
        long ruleBlockAttempts;
        long ruleBlockWrites;
        final long[] hourlyBlocked = new long[24];
        final long[] hourlyAllowed = new long[24];
        final Map<String, Long> byCategory = new HashMap<>(8);
        final Map<String, Long> byProvider = new HashMap<>(32);
        final Map<String, Long> byDomain = new HashMap<>(64);
        final Map<String, Long> byRule = new HashMap<>(64);

        DayBucket(String dayKey) {
            this.dayKey = dayKey;
        }

        DayBucket deepCopy() {
            DayBucket c = new DayBucket(dayKey);
            c.blocked = blocked;
            c.allowed = allowed;
            c.failed = failed;
            c.paused = paused;
            c.rawBlocked = rawBlocked;
            c.rawAllowed = rawAllowed;
            c.rawFailed = rawFailed;
            c.rawPaused = rawPaused;
            c.cacheHits = cacheHits;
            c.ruleBlockAttempts = ruleBlockAttempts;
            c.ruleBlockWrites = ruleBlockWrites;
            System.arraycopy(hourlyBlocked, 0, c.hourlyBlocked, 0, 24);
            System.arraycopy(hourlyAllowed, 0, c.hourlyAllowed, 0, 24);
            c.byCategory.putAll(byCategory);
            c.byProvider.putAll(byProvider);
            c.byDomain.putAll(byDomain);
            c.byRule.putAll(byRule);
            return c;
        }
    }

    // Sorted by yyyy-MM-dd ascending; strictly capped to MAX_RETENTION_DAYS.
    private final TreeMap<String, DayBucket> days = new TreeMap<>();
    private final AtomicLong clearEpoch = new AtomicLong(0L);
    private long mutationSeq = 0L;
    private File storageFile;
    private boolean dirty = false;

    public void attachStorageDir(File dir) {
        if (dir == null) return;
        this.storageFile = new File(dir, FILE_NAME);
        loadFromDisk();
    }

    public File getStorageFile() {
        return storageFile;
    }

    public long getClearEpoch() {
        return clearEpoch.get();
    }

    public boolean isDirty() {
        return dirty;
    }

    /** Marks the cleared history dirty so the next ordered write removes the old data. */
    public void clearInMemoryAndAdvanceEpoch() {
        days.clear();
        dirty = storageFile != null;
        mutationSeq++;
        clearEpoch.incrementAndGet();
    }

    public void clear() {
        clearInMemoryAndAdvanceEpoch();
        saveToDisk();
    }

    public void recordRaw(long nowMs, VpnStateStore.Outcome outcome, boolean cacheHit, TimeZone tz) {
        String key = formatDayKey(nowMs, tz);
        DayBucket b = getOrCreateDay(key);
        switch (outcome) {
            case BLOCKED: b.rawBlocked++; break;
            case ALLOWED: b.rawAllowed++; break;
            case FAILED:  b.rawFailed++;  break;
            case PAUSED:  b.rawPaused++;  break;
        }
        if (cacheHit) {
            b.cacheHits++;
        }
        pruneOlderDays(key);
        mutationSeq++;
        dirty = true;
    }

    /** Counts one raw rule block attempt; {@code written} when its response reached the TUN. */
    public void recordRuleBlock(long nowMs, boolean written, TimeZone tz) {
        String key = formatDayKey(nowMs, tz);
        DayBucket b = getOrCreateDay(key);
        b.ruleBlockAttempts++;
        if (written) {
            b.ruleBlockWrites++;
        }
        pruneOlderDays(key);
        mutationSeq++;
        dirty = true;
    }

    public void recordDedupEvent(
            long nowMs,
            VpnStateStore.Outcome outcome,
            String domain,
            String ruleId,
            String provider,
            String category,
            TimeZone tz) {
        Calendar cal = Calendar.getInstance(tz);
        cal.setTimeInMillis(nowMs);
        String key = formatCalendarDay(cal);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        if (hour < 0 || hour > 23) hour = 0;

        DayBucket b = getOrCreateDay(key);
        switch (outcome) {
            case BLOCKED:
                b.blocked++;
                b.hourlyBlocked[hour]++;
                String cat = normalizeCat(category);
                String prov = normalizeProvider(provider);
                String dom = (domain == null || domain.isEmpty()) ? BlocklistEngine.PROVIDER_UNKNOWN : sanitizeField(domain);
                String rid = (ruleId == null || ruleId.isEmpty()) ? "unknown" : sanitizeField(ruleId);
                addBounded(b.byCategory, cat, 1L, 16);
                addBounded(b.byProvider, prov, 1L, MAX_PROVIDERS_PER_DAY);
                addBounded(b.byDomain, dom, 1L, MAX_DOMAINS_PER_DAY);
                addBounded(b.byRule, rid, 1L, MAX_RULES_PER_DAY);
                break;
            case ALLOWED:
                b.allowed++;
                b.hourlyAllowed[hour]++;
                break;
            case FAILED:
                b.failed++;
                break;
            case PAUSED:
                b.paused++;
                break;
        }
        pruneOlderDays(key);
        mutationSeq++;
        dirty = true;
    }

    public WindowSummary buildSummary(Range range, long nowMs, TimeZone tz) {
        Calendar cal = Calendar.getInstance(tz);
        cal.setTimeInMillis(nowMs);
        String todayKey = formatCalendarDay(cal);

        int windowDays;
        switch (range) {
            case TODAY: windowDays = 1; break;
            case LAST_7_DAYS: windowDays = 7; break;
            case LAST_30_DAYS: windowDays = 30; break;
            case ALL_TIME:
            default: windowDays = MAX_RETENTION_DAYS; break;
        }

        // Compute ordered list of calendar day keys for trend
        List<String> trendKeys = new ArrayList<>(windowDays);
        Calendar cursor = (Calendar) cal.clone();
        cursor.add(Calendar.DAY_OF_YEAR, -(windowDays - 1));
        for (int i = 0; i < windowDays; i++) {
            trendKeys.add(formatCalendarDay(cursor));
            cursor.add(Calendar.DAY_OF_YEAR, 1);
        }
        String startKey = trendKeys.get(0);

        long blocked = 0L;
        long allowed = 0L;
        long failed = 0L;
        long paused = 0L;
        long rawTotal = 0L;
        long cacheHits = 0L;
        long ruleBlockAttempts = 0L;
        long ruleBlockWrites = 0L;
        long[] hourlyBlocked = new long[24];
        long[] hourlyAllowed = new long[24];

        Map<String, Long> catAgg = new HashMap<>(8);
        Map<String, Long> provAgg = new HashMap<>(64);
        Map<String, Long> domAgg = new HashMap<>(128);
        Map<String, Long> ruleAgg = new HashMap<>(128);

        for (Map.Entry<String, DayBucket> entry : days.entrySet()) {
            String dk = entry.getKey();
            if (range != Range.ALL_TIME && (dk.compareTo(startKey) < 0 || dk.compareTo(todayKey) > 0)) {
                continue;
            }
            DayBucket b = entry.getValue();
            blocked += b.blocked;
            allowed += b.allowed;
            failed += b.failed;
            paused += b.paused;
            rawTotal += (b.rawBlocked + b.rawAllowed + b.rawFailed + b.rawPaused);
            cacheHits += b.cacheHits;
            ruleBlockAttempts += b.ruleBlockAttempts;
            ruleBlockWrites += b.ruleBlockWrites;

            mergeMap(catAgg, b.byCategory);
            mergeMap(provAgg, b.byProvider);
            mergeMap(domAgg, b.byDomain);
            mergeMap(ruleAgg, b.byRule);

            if (dk.equals(todayKey)) {
                System.arraycopy(b.hourlyBlocked, 0, hourlyBlocked, 0, 24);
                System.arraycopy(b.hourlyAllowed, 0, hourlyAllowed, 0, 24);
            }
        }

        List<DayTrendPoint> trend = new ArrayList<>(trendKeys.size());
        for (String dk : trendKeys) {
            DayBucket b = days.get(dk);
            if (b != null) {
                trend.add(new DayTrendPoint(dk, b.blocked, b.allowed, b.failed));
            } else {
                trend.add(new DayTrendPoint(dk, 0L, 0L, 0L));
            }
        }

        boolean domApprox = domAgg.containsKey(BUCKET_OTHER);
        boolean provApprox = provAgg.containsKey(BUCKET_OTHER);
        boolean ruleApprox = ruleAgg.containsKey(BUCKET_OTHER);

        return new WindowSummary(
                range,
                blocked,
                allowed,
                failed,
                paused,
                rawTotal,
                cacheHits,
                ruleBlockAttempts,
                ruleBlockWrites,
                sortDescMap(catAgg),
                sortDescMap(provAgg),
                topN(domAgg, 10, false, true),
                topN(provAgg, 10, false, true),
                topN(ruleAgg, 10, false, true),
                domApprox,
                provApprox,
                ruleApprox,
                hourlyBlocked,
                hourlyAllowed,
                trend);
    }

    public int getRetainedDayCount() {
        return days.size();
    }

    /**
     * Captures a minimal deep-copied snapshot for off-lock disk persistence (fast, zero I/O).
     */
    public PersistedSnapshot captureSnapshotForDisk() {
        if (storageFile == null || !dirty) return null;
        List<DayBucket> copies = new ArrayList<>(days.size());
        for (DayBucket b : days.values()) {
            copies.add(b.deepCopy());
        }
        return new PersistedSnapshot(storageFile, mutationSeq, clearEpoch.get(), copies);
    }

    public void markFlushedIfUnchanged(long flushedMutationSeq) {
        if (mutationSeq == flushedMutationSeq) {
            dirty = false;
        }
    }

    /**
     * Persists a captured snapshot off the hot-path state lock:
     * - Applies bounded Other-folding degradation if serialized output exceeds MAX_STORAGE_BYTES (256 KiB),
     *   preserving exact category/provider/domain totals so persistence never permanently stalls.
     * - Aborts cleanly if clearEpoch changed mid-flight (cleared data can never resurrect).
     * - Writes to temp file + fsync + atomic replace without ever deleting the old file before replacement.
     */
    public static boolean writeSnapshotToDisk(PersistedSnapshot snap, LongSupplier currentClearEpoch) {
        if (snap == null || snap.targetFile == null) return true;
        if (currentClearEpoch != null && currentClearEpoch.getAsLong() != snap.clearEpoch) {
            return false;
        }

        if (snap.dayCopies.isEmpty()) {
            try {
                Files.deleteIfExists(new File(snap.targetFile.getParentFile(), FILE_NAME + ".tmp").toPath());
                Files.deleteIfExists(snap.targetFile.toPath());
                return true;
            } catch (IOException e) {
                return false;
            }
        }

        byte[] data = serializeWithinBudget(snap.dayCopies, MAX_STORAGE_BYTES);
        if (data == null) {
            return false;
        }

        if (currentClearEpoch != null && currentClearEpoch.getAsLong() != snap.clearEpoch) {
            return false;
        }

        File target = snap.targetFile;
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, FILE_NAME + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.getFD().sync();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }

        if (currentClearEpoch != null && currentClearEpoch.getAsLong() != snap.clearEpoch) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }

        try {
            try {
                Files.move(tmp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException e) {
            // Never delete existing targetFile on move failure; clean up tmp only.
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
    }

    private static byte[] serializeWithinBudget(List<DayBucket> buckets, int maxBytes) {
        byte[] data = serializeBuckets(buckets);
        if (data.length <= maxBytes) return data;

        // Progressive bounded degradation preserving exact sum(byCategory) == sum(byProvider) == sum(byDomain) == blocked
        int[][] tiers = new int[][]{
                {32, 16, 16},
                {16, 8, 8},
                {8, 0, 0},
                {0, 0, 0}
        };
        for (int[] tier : tiers) {
            for (DayBucket b : buckets) {
                foldMapToCap(b.byProvider, tier[0]);
                foldMapToCap(b.byDomain, tier[1]);
                foldMapToCap(b.byRule, tier[2]);
            }
            data = serializeBuckets(buckets);
            if (data.length <= maxBytes) return data;
        }

        // Last resort: drop oldest days until within strict 256 KiB cap
        while (buckets.size() > 1) {
            buckets.remove(0);
            data = serializeBuckets(buckets);
            if (data.length <= maxBytes) return data;
        }
        return (data.length <= maxBytes) ? data : null;
    }

    private static void foldMapToCap(Map<String, Long> map, int keepNamedCount) {
        if (map.isEmpty()) return;
        long total = 0L;
        List<Map.Entry<String, Long>> named = new ArrayList<>(map.size());
        long other = 0L;
        for (Map.Entry<String, Long> e : map.entrySet()) {
            long v = e.getValue() != null ? e.getValue() : 0L;
            if (v <= 0L) continue;
            total += v;
            if (BUCKET_OTHER.equals(e.getKey())) {
                other += v;
            } else {
                named.add(e);
            }
        }
        if (named.size() <= keepNamedCount) return;
        Collections.sort(named, (a, b) -> {
            int cmp = Long.compare(b.getValue(), a.getValue());
            return (cmp != 0) ? cmp : a.getKey().compareTo(b.getKey());
        });
        map.clear();
        long kept = 0L;
        for (int i = 0; i < named.size(); i++) {
            Map.Entry<String, Long> e = named.get(i);
            if (i < keepNamedCount) {
                map.put(e.getKey(), e.getValue());
                kept += e.getValue();
            } else {
                other += e.getValue();
            }
        }
        if (other > 0L) {
            map.put(BUCKET_OTHER, other);
        }
        // Sanity: kept + other == total
        if (kept + other != total && total > kept) {
            map.put(BUCKET_OTHER, total - kept);
        }
    }

    private static byte[] serializeBuckets(List<DayBucket> buckets) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("ADSHIELD_STATS_V1\n");
        for (DayBucket b : buckets) {
            sb.append("D|").append(b.dayKey)
                    .append('|').append(b.blocked)
                    .append('|').append(b.allowed)
                    .append('|').append(b.failed)
                    .append('|').append(b.paused)
                    .append('|').append(b.rawBlocked)
                    .append('|').append(b.rawAllowed)
                    .append('|').append(b.rawFailed)
                    .append('|').append(b.rawPaused)
                    .append('|').append(b.cacheHits)
                    .append('\n');
            // Separate 4-field line: readers before W5.7 ignore it and keep the D line format.
            if (b.ruleBlockAttempts > 0L) {
                sb.append("X|").append(b.dayKey)
                        .append('|').append(b.ruleBlockAttempts)
                        .append('|').append(b.ruleBlockWrites)
                        .append('\n');
            }

            sb.append("HB|").append(b.dayKey);
            for (int h = 0; h < 24; h++) sb.append('|').append(b.hourlyBlocked[h]);
            sb.append('\n');

            sb.append("HA|").append(b.dayKey);
            for (int h = 0; h < 24; h++) sb.append('|').append(b.hourlyAllowed[h]);
            sb.append('\n');

            appendMapLines(sb, "C", b.dayKey, b.byCategory);
            appendMapLines(sb, "P", b.dayKey, b.byProvider);
            appendMapLines(sb, "M", b.dayKey, b.byDomain);
            appendMapLines(sb, "R", b.dayKey, b.byRule);
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Direct synchronous save helper (used by standalone unit tests).
     */
    public boolean saveToDisk() {
        PersistedSnapshot snap = captureSnapshotForDisk();
        if (snap == null) return true;
        boolean ok = writeSnapshotToDisk(snap, clearEpoch::get);
        if (ok) {
            markFlushedIfUnchanged(snap.mutationSeq);
        }
        return ok;
    }

    public void loadFromDisk() {
        days.clear();
        dirty = false;
        if (storageFile == null || !storageFile.isFile() || storageFile.length() > MAX_STORAGE_BYTES) {
            return;
        }
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(storageFile), StandardCharsets.UTF_8))) {
            String header = br.readLine();
            if (!"ADSHIELD_STATS_V1".equals(header)) {
                return;
            }
            String line;
            while ((line = br.readLine()) != null) {
                parseLine(line);
            }
            while (days.size() > MAX_RETENTION_DAYS) {
                days.pollFirstEntry();
            }
        } catch (Throwable ignored) {
            // Corrupt file fails safely without breaking VPN
        }
    }

    private void parseLine(String line) {
        if (line == null || line.isEmpty()) return;
        String[] p = line.split("\\|", -1);
        if (p.length < 3) return;
        String tag = p[0];
        String dk = p[1];
        if (dk.length() != 10) return;

        try {
            if ("D".equals(tag) && p.length == 11) {
                DayBucket b = getOrCreateDay(dk);
                b.blocked = Math.max(0L, Long.parseLong(p[2]));
                b.allowed = Math.max(0L, Long.parseLong(p[3]));
                b.failed = Math.max(0L, Long.parseLong(p[4]));
                b.paused = Math.max(0L, Long.parseLong(p[5]));
                b.rawBlocked = Math.max(0L, Long.parseLong(p[6]));
                b.rawAllowed = Math.max(0L, Long.parseLong(p[7]));
                b.rawFailed = Math.max(0L, Long.parseLong(p[8]));
                b.rawPaused = Math.max(0L, Long.parseLong(p[9]));
                b.cacheHits = Math.max(0L, Long.parseLong(p[10]));
            } else if ("HB".equals(tag) && p.length == 26) {
                DayBucket b = getOrCreateDay(dk);
                for (int h = 0; h < 24; h++) b.hourlyBlocked[h] = Math.max(0L, Long.parseLong(p[2 + h]));
            } else if ("HA".equals(tag) && p.length == 26) {
                DayBucket b = getOrCreateDay(dk);
                for (int h = 0; h < 24; h++) b.hourlyAllowed[h] = Math.max(0L, Long.parseLong(p[2 + h]));
            } else if ("X".equals(tag) && p.length == 4) {
                long attempts = Long.parseLong(p[2]);
                long writes = Long.parseLong(p[3]);
                if (attempts <= 0L || writes < 0L || writes > attempts) return;
                DayBucket b = getOrCreateDay(dk);
                b.ruleBlockAttempts = attempts;
                b.ruleBlockWrites = writes;
            } else if (p.length == 4) {
                long v = Long.parseLong(p[3]);
                if (v <= 0L) return;
                DayBucket b = getOrCreateDay(dk);
                if ("C".equals(tag)) addBounded(b.byCategory, p[2], v, 16);
                else if ("P".equals(tag)) addBounded(b.byProvider, p[2], v, MAX_PROVIDERS_PER_DAY);
                else if ("M".equals(tag)) addBounded(b.byDomain, p[2], v, MAX_DOMAINS_PER_DAY);
                else if ("R".equals(tag)) addBounded(b.byRule, p[2], v, MAX_RULES_PER_DAY);
            }
        } catch (NumberFormatException ignored) {
            // Skip malformed lines cleanly
        }
    }

    private DayBucket getOrCreateDay(String dayKey) {
        DayBucket b = days.get(dayKey);
        if (b == null) {
            b = new DayBucket(dayKey);
            days.put(dayKey, b);
        }
        return b;
    }

    private void pruneOlderDays(String latestDayKey) {
        while (days.size() > MAX_RETENTION_DAYS) {
            String oldest = days.firstKey();
            String victim = oldest.equals(latestDayKey) ? days.lastKey() : oldest;
            days.remove(victim);
        }
    }

    private static void addBounded(Map<String, Long> map, String key, long delta, int cap) {
        if (delta <= 0L) return;
        Long existing = map.get(key);
        if (existing != null) {
            map.put(key, existing + delta);
        } else if (map.size() < cap || BUCKET_OTHER.equals(key)) {
            map.put(key, delta);
        } else {
            Long other = map.get(BUCKET_OTHER);
            map.put(BUCKET_OTHER, (other != null ? other : 0L) + delta);
        }
    }

    private static void mergeMap(Map<String, Long> dst, Map<String, Long> src) {
        for (Map.Entry<String, Long> e : src.entrySet()) {
            Long prev = dst.get(e.getKey());
            dst.put(e.getKey(), (prev != null ? prev : 0L) + e.getValue());
        }
    }

    private static Map<String, Long> sortDescMap(Map<String, Long> src) {
        List<Map.Entry<String, Long>> list = new ArrayList<>(src.entrySet());
        Collections.sort(list, (a, b) -> {
            int cmp = Long.compare(b.getValue(), a.getValue());
            return (cmp != 0) ? cmp : a.getKey().compareTo(b.getKey());
        });
        Map<String, Long> out = new LinkedHashMap<>(list.size());
        for (Map.Entry<String, Long> e : list) {
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    public static List<RankItem> topN(Map<String, Long> src, int n, boolean foldRemainderIntoOther) {
        return topN(src, n, foldRemainderIntoOther, false);
    }

    public static List<RankItem> topN(
            Map<String, Long> src, int n, boolean foldRemainderIntoOther, boolean excludeOtherBucket) {
        List<Map.Entry<String, Long>> list = new ArrayList<>(src.entrySet());
        Collections.sort(list, new Comparator<Map.Entry<String, Long>>() {
            @Override
            public int compare(Map.Entry<String, Long> a, Map.Entry<String, Long> b) {
                int cmp = Long.compare(b.getValue(), a.getValue());
                return (cmp != 0) ? cmp : a.getKey().compareTo(b.getKey());
            }
        });
        List<RankItem> out = new ArrayList<>(Math.min(list.size(), n + 1));
        long otherSum = 0L;
        for (int i = 0; i < list.size(); i++) {
            Map.Entry<String, Long> e = list.get(i);
            boolean isOther = BUCKET_OTHER.equals(e.getKey());
            if (excludeOtherBucket && isOther) {
                continue;
            }
            if (out.size() < n && (!foldRemainderIntoOther || !isOther)) {
                out.add(new RankItem(e.getKey(), e.getValue()));
            } else if (foldRemainderIntoOther) {
                otherSum += e.getValue();
            }
        }
        if (foldRemainderIntoOther && otherSum > 0L) {
            out.add(new RankItem(BUCKET_OTHER, otherSum));
        }
        return out;
    }

    private static void appendMapLines(StringBuilder sb, String tag, String dayKey, Map<String, Long> map) {
        for (Map.Entry<String, Long> e : map.entrySet()) {
            if (e.getValue() <= 0L) continue;
            sb.append(tag).append('|').append(dayKey).append('|')
                    .append(sanitizeField(e.getKey())).append('|').append(e.getValue()).append('\n');
        }
    }

    private static String normalizeCat(String cat) {
        return BlocklistEngine.normalizeCategory(cat);
    }

    private static String normalizeProvider(String provider) {
        if (provider == null || provider.trim().isEmpty()) return BlocklistEngine.PROVIDER_UNKNOWN;
        return sanitizeField(provider.trim());
    }

    private static String sanitizeField(String s) {
        return s.replace('|', '_').replace('\n', ' ').replace('\r', ' ');
    }

    public static String formatDayKey(long ms, TimeZone tz) {
        Calendar c = Calendar.getInstance(tz);
        c.setTimeInMillis(ms);
        return formatCalendarDay(c);
    }

    private static String formatCalendarDay(Calendar c) {
        return String.format(Locale.US, "%04d-%02d-%02d",
                c.get(Calendar.YEAR),
                c.get(Calendar.MONTH) + 1,
                c.get(Calendar.DAY_OF_MONTH));
    }
}
