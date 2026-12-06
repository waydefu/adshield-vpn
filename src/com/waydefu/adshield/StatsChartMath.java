package com.waydefu.adshield;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java chart slice, sweep-angle, and accessibility label calculations shared by DonutChartView and JVM tests.
 */
public final class StatsChartMath {

    /** Categorical colours followed by the "Other" colour (last entry is always Other). */
    public static final int[] PALETTE = buildPalette();

    private static int[] buildPalette() {
        int n = UiPalette.CATEGORICAL.length;
        int[] p = java.util.Arrays.copyOf(UiPalette.CATEGORICAL, n + 1);
        p[n] = UiPalette.CATEGORICAL_OTHER;
        return p;
    }

    public static final class Slice {
        public final String key;
        public final String label;
        public final long count;
        public final double percent; // 0..100
        public final double startAngle;
        public final double sweepAngle;
        public final int color;

        public Slice(String key, String label, long count, double percent, double startAngle, double sweepAngle, int color) {
            this.key = key;
            this.label = label;
            this.count = count;
            this.percent = percent;
            this.startAngle = startAngle;
            this.sweepAngle = sweepAngle;
            this.color = color;
        }
    }

    private StatsChartMath() {}

    public static String categoryDisplayLabel(String cat) {
        if (cat == null) return "未知 (Unknown)";
        switch (cat) {
            case BlocklistEngine.CAT_AD: return "廣告 (ad)";
            case BlocklistEngine.CAT_TRACKER: return "追蹤 (tracker)";
            case BlocklistEngine.CAT_ANALYTICS: return "分析 (analytics)";
            case BlocklistEngine.CAT_SYSTEM_AD: return "系統廣告 (system_ad)";
            default: return "未知 (Unknown)";
        }
    }

    /**
     * Converts a count map into sorted donut slices (up to maxMainSlices + Other),
     * preserving counts and proportional sweep angles.
     */
    public static List<Slice> buildSlices(Map<String, Long> counts, int maxMainSlices, boolean isCategoryMap) {
        if (counts == null || counts.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        long total = 0L;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            if (e.getValue() != null && e.getValue() > 0L) {
                entries.add(e);
                total += e.getValue();
            }
        }
        if (total <= 0L || entries.isEmpty()) {
            return Collections.emptyList();
        }

        Collections.sort(entries, (a, b) -> {
            int cmp = Long.compare(b.getValue(), a.getValue());
            return (cmp != 0) ? cmp : a.getKey().compareTo(b.getKey());
        });

        List<String> keys = new ArrayList<>();
        List<Long> vals = new ArrayList<>();
        long otherSum = 0L;
        for (Map.Entry<String, Long> e : entries) {
            if (StatsHistoryStore.BUCKET_OTHER.equals(e.getKey())) {
                otherSum += e.getValue();
            } else if (keys.size() < maxMainSlices) {
                keys.add(e.getKey());
                vals.add(e.getValue());
            } else {
                otherSum += e.getValue();
            }
        }
        if (otherSum > 0L) {
            keys.add(StatsHistoryStore.BUCKET_OTHER);
            vals.add(otherSum);
        }

        int n = keys.size();
        List<Slice> out = new ArrayList<>(n);
        double degrees = 0.0;
        for (int i = 0; i < n; i++) {
            String k = keys.get(i);
            long v = vals.get(i);
            double pct = (v * 100.0) / total;
            String lbl = isCategoryMap ? categoryDisplayLabel(k)
                    : (StatsHistoryStore.BUCKET_OTHER.equals(k) ? "其他 (Other)" : k);
            int color = StatsHistoryStore.BUCKET_OTHER.equals(k)
                    ? PALETTE[PALETTE.length - 1]
                    : PALETTE[i % (PALETTE.length - 1)];
            double sweep = (v * 360.0) / total;
            if (i == n - 1 && degrees < 360.0) sweep = 360.0 - degrees;
            out.add(new Slice(k, lbl, v, pct, degrees - 90.0, sweep, color));
            degrees += sweep;
        }
        return out;
    }

    static double sliceGap(List<Slice> slices) {
        if (slices.size() <= 1) return 0.0;
        double gap = 1.5;
        for (Slice slice : slices) gap = Math.min(gap, slice.sweepAngle / 2.0);
        return gap;
    }

    static boolean containsAngle(Slice slice, double angle, double gap) {
        if (angle < -90.0) angle += 360.0;
        return angle >= slice.startAngle + gap / 2.0
                && angle < slice.startAngle + slice.sweepAngle - gap / 2.0;
    }

    public static String formatPercent(double pct) {
        if (pct <= 0.0) return "0%";
        if (pct < 0.1) return "<0.1%";
        if (pct < 10.0) return String.format(Locale.US, "%.1f%%", pct);
        return Math.round(pct) + "%";
    }

    public static String buildAccessibilitySummary(String chartTitle, long total, List<Slice> slices) {
        if (total <= 0L || slices == null || slices.isEmpty()) {
            return chartTitle + "，目前尚無攔截資料";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(chartTitle).append("，總計 ").append(total).append(" 次 DNS 攔截：");
        for (int i = 0; i < slices.size(); i++) {
            Slice s = slices.get(i);
            if (i > 0) sb.append("、");
            sb.append(s.label).append(' ').append(s.count).append(" 次（").append(formatPercent(s.percent)).append("）");
        }
        return sb.toString();
    }
}
