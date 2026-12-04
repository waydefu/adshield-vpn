import com.waydefu.adshield.StatsChartMath;
import com.waydefu.adshield.StatsHistoryStore;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure JVM unit tests for W3 native chart math:
 * - Empty state, single-slice 360deg, tiny-slice >= 3deg minimum sweep, sum == 360deg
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

        // 3. Many slices + tiny slice => Other folded, sum(count) exact, sum(sweep) == 360, tiny >= 3 deg
        Map<String, Long> prov = new LinkedHashMap<>();
        prov.put("Google AdMob", 900L);
        prov.put("AppLovin", 50L);
        prov.put("Unity Ads", 20L);
        prov.put("Airbridge", 15L);
        prov.put("Unknown", 10L);
        prov.put("TinyNet", 1L);   // 0.1% => must still get >= 3 deg sweep
        prov.put("Tail1", 2L);
        prov.put("Tail2", 2L);

        List<StatsChartMath.Slice> slices = StatsChartMath.buildSlices(prov, 6, false);
        assertTrue(slices.size() == 7, "6 main + 1 Other = 7 slices, got " + slices.size());
        long sumCount = 0L;
        float sumAngle = 0f;
        for (StatsChartMath.Slice s : slices) {
            sumCount += s.count;
            sumAngle += s.sweepAngle;
            assertTrue(s.sweepAngle >= 2.99f, "min sweep >= 3deg for " + s.key + ", got " + s.sweepAngle);
        }
        assertTrue(sumCount == 1000L, "exact count sum == 1000, got " + sumCount);
        assertTrue(Math.abs(sumAngle - 360f) < 0.1f, "angle sum == 360, got " + sumAngle);
        assertTrue(StatsHistoryStore.BUCKET_OTHER.equals(slices.get(slices.size() - 1).key), "last slice is Other");

        String a11y = StatsChartMath.buildAccessibilitySummary("供應商分布", 1000L, slices);
        assertTrue(a11y.contains("Google AdMob") && a11y.contains("Unknown") && a11y.contains("其他 (Other)"),
                "accessibility text includes main, Unknown, and Other");

        System.out.println("ALL_STATS_CHART_TESTS_PASS");
    }
}
