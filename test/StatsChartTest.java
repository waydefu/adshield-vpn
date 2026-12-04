package com.waydefu.adshield;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure JVM unit tests for W3 native chart math:
 * - Empty state, single-slice 360deg, proportional tiny slices, sum == 360deg
 * - Exact count reconciliation with Other folding & Unknown labeling
 * - Accessibility summary text generation
 */
public final class StatsChartTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        // 1. Empty state
        List<StatsChartMath.Slice> empty = StatsChartMath.buildSlices(Collections.emptyMap(), 6, false);
        assertTrue(empty.isEmpty(), "empty map => empty slices");
        String emptyA11y = StatsChartMath.buildAccessibilitySummary("供應商分布", 0, empty);
        assertTrue(emptyA11y.contains("尚無"), "empty accessibility summary");

        // 2. Single slice => full 360 degrees
        List<StatsChartMath.Slice> single = StatsChartMath.buildSlices(Collections.singletonMap("ad", 42L), 6, true);
        assertTrue(single.size() == 1 && Math.abs(single.get(0).sweepAngle - 360f) < 0.01f, "single slice == 360 deg");
        assertTrue(single.get(0).count == 42L && single.get(0).label.contains("廣告"), "category label exact");

        // 3. Many slices + tiny slice => Other folded, sum(count) exact, sum(sweep) == 360
        Map<String, Long> prov = new LinkedHashMap<>();
        prov.put("Google AdMob", 900L);
        prov.put("AppLovin", 50L);
        prov.put("Unity Ads", 20L);
        prov.put("Airbridge", 15L);
        prov.put("Unknown", 10L);
        prov.put("TinyNet", 1L);
        prov.put("Tail1", 2L);
        prov.put("Tail2", 2L);

        List<StatsChartMath.Slice> slices = StatsChartMath.buildSlices(prov, 6, false);
        assertTrue(slices.size() == 7, "6 main + 1 Other = 7 slices, got " + slices.size());
        long sumCount = 0L;
        double sumAngle = 0.0;
        for (StatsChartMath.Slice s : slices) {
            sumCount += s.count;
            sumAngle += s.sweepAngle;
            assertTrue(Math.abs(s.sweepAngle - s.count * 0.36) < 1e-10, "proportional sweep for " + s.key);
        }
        assertTrue(sumCount == 1000L, "exact count sum == 1000, got " + sumCount);
        assertTrue(sumAngle == 360.0, "angle sum == 360, got " + sumAngle);
        assertTrue(StatsHistoryStore.BUCKET_OTHER.equals(slices.get(slices.size() - 1).key), "last slice is Other");

        String a11y = StatsChartMath.buildAccessibilitySummary("供應商分布", 1000L, slices);
        assertTrue(a11y.contains("Google AdMob") && a11y.contains("Unknown") && a11y.contains("其他 (Other)"),
                "accessibility text includes main, Unknown, and Other");

        List<StatsChartMath.Slice> skewed = StatsChartMath.buildSlices(Map.of("large", 9999L, "small", 1L), 6, false);
        StatsChartMath.Slice tiny = skewed.get(1);
        assertTrue(Math.abs(tiny.sweepAngle - 0.036) < 1e-10, "0.01% slice has a 0.036 degree sweep");
        assertTrue("<0.1%".equals(StatsChartMath.formatPercent(tiny.percent)), "tiny slice label");
        assertTrue("0.1%".equals(StatsChartMath.formatPercent(0.1)), "label at threshold");
        assertTrue("0%".equals(StatsChartMath.formatPercent(0)), "zero label");
        double gap = StatsChartMath.sliceGap(skewed);
        assertTrue(gap > 0.0 && gap <= tiny.sweepAngle / 2.0, "gap leaves the tiny arc drawable");
        assertTrue(StatsChartMath.containsAngle(tiny, tiny.startAngle + tiny.sweepAngle / 2.0 - 360.0, gap),
                "wrapped touch inside tiny arc");
        assertTrue(!StatsChartMath.containsAngle(tiny, tiny.startAngle - 360.0, gap)
                && !StatsChartMath.containsAngle(skewed.get(0), tiny.startAngle - 360.0, gap),
                "touch in the gap selects neither arc");
        assertTrue(StatsChartMath.sliceGap(single) == 0.0
                && StatsChartMath.containsAngle(single.get(0), -90.0, 0.0), "single slice has no gap");

        System.out.println("ALL_STATS_CHART_TESTS_PASS");
    }
}
