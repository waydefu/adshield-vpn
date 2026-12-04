package com.waydefu.adshield;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
        ALL_TIME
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
        public final Map<String, Long> byCategory;
        public final Map<String, Long> byProvider;
        public final List<RankItem> topDomains;
        public final List<RankItem> topProviders;
        public final List<RankItem> topRules;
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
                Map<String, Long> byCategory,
                Map<String, Long> byProvider,
                List<RankItem> topDomains,
                List<RankItem> topProviders,
                List<RankItem> topRules,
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
            this.byCategory = byCategory;
            this.byProvider = byProvider;
            this.topDomains = topDomains;
            this.topProviders = topProviders;
            this.topRules = topRules;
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
        final long[] hourlyBlocked = new long[24];
        final long[] hourlyAllowed = new long[24];
        final Map<String, Long> byCategory = new HashMap<>(8);
        final Map<String, Long> byProvider = new HashMap<>(32);
        final Map<String, Long> byDomain = new HashMap<>(64);
        final Map<String, Long> byRule = new HashMap<>(64);

        DayBucket(String dayKey) {
            this.dayKey = dayKey;
        }
    }

    // Sorted by yyyy-MM-dd ascending; strictly capped to MAX_RETENTION_DAYS.
    private final TreeMap<String, DayBucket> days = new TreeMap<>();
    private File storageFile;
    private boolean dirty = false;

    public void attachStorageDir(File dir) {
        if (dir == null) return;
        this.storageFile = new File(dir, FILE_NAME);
        loadFromDisk();
    }

    public boolean isDirty() {
        return dirty;
    }

    public void clear() {
        days.clear();
        dirty = false;
        if (storageFile != null && storageFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            storageFile.delete();
        }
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

        return new WindowSummary(
                range,
                blocked,
                allowed,
                failed,
                paused,
                rawTotal,
                cacheHits,
                sortDescMap(catAgg),
                sortDescMap(provAgg),
                topN(domAgg, 10, false),
                topN(provAgg, 10, false),
                topN(ruleAgg, 10, false),
                hourlyBlocked,
                hourlyAllowed,
                trend);
    }

    public int getRetainedDayCount() {
        return days.size();
    }

    /**
     * Persists all retained day summaries atomically via temp file + fsync + rename.
     */
    public boolean saveToDisk() {
        if (storageFile == null || !dirty) return true;
        StringBuilder sb = new StringBuilder(4096);
        sb.append("ADSHIELD_STATS_V1\n");
        for (DayBucket b : days.values()) {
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

        byte[] data = sb.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_STORAGE_BYTES) {
            return false;
        }
        File parent = storageFile.getParentFile();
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
        if (!tmp.renameTo(storageFile)) {
            //noinspection ResultOfMethodCallIgnored
            storageFile.delete();
            if (!tmp.renameTo(storageFile)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return false;
            }
        }
        dirty = false;
        return true;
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
            if (i < n && (!foldRemainderIntoOther || !BUCKET_OTHER.equals(e.getKey()))) {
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
