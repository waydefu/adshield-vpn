package com.waydefu.adshield;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

public final class AppCopyTest {
    private static void check(boolean ok, String msg) {
        if (!ok) {
            System.err.println("FAIL: " + msg);
            System.exit(1);
        }
    }

    private static String text(List<String[]> rows, String label) {
        for (String[] r : rows) if (r[0].equals(label)) return r[1];
        return null;
    }

    public static void main(String[] args) {
        List<String[]> empty = AppCopy.insight("今日", 0, 0, "—", null, 0, new long[24], 0, 0, 0);
        check(empty.size() == 1 && AppCopy.INSIGHT_EMPTY.equals(empty.get(0)[1]), "no samples -> single empty row");

        long[] hourly = new long[24];
        hourly[9] = 3;
        hourly[14] = 8;
        List<String[]> rows = AppCopy.insight("今日", 24, 170, "12%", "Xiaomi", 11, hourly, 36, 36, 0);
        check(text(rows, "主要發現").contains("攔截 24 次、放行 170 次，合計 194 次"), "totals add up");
        check(text(rows, "攔截比例").startsWith("12%"), "ratio passed through");
        check(text(rows, "供應商分析").startsWith("Xiaomi 以 11 次"), "top provider");
        check(text(rows, "時段分析").startsWith("攔截高峰在 14 時（8 次）"), "peak hour is the max");
        check(text(rows, "攔截成功").startsWith("36／36。所有應攔截"), "full success");
        check(text(rows, "異常偵測").startsWith("失敗 0 次"), "no failures");

        List<String[]> multi = AppCopy.insight("近 7 日", 5, 5, "50%", null, 0, null, 4, 5, 2);
        check(text(multi, "供應商分析") == null, "no provider row without a provider");
        check(text(multi, "時段分析").startsWith("本區間以日為單位"), "multi-day has no hourly peak");
        check(text(multi, "攔截成功").startsWith("4／5。其中 1 筆未能完成攔截"), "partial success is reported, not hidden");
        check(text(multi, "異常偵測").startsWith("失敗 2 次"), "failures reported");

        List<String[]> quiet = AppCopy.insight("今日", 0, 7, "0%", null, 0, new long[24], 0, 0, 0);
        check(text(quiet, "時段分析").startsWith("本期間沒有攔截"), "no peak without blocks");
        check(text(quiet, "攔截成功").startsWith("—"), "no attempts -> dash");

        Random r = new Random(7);
        for (int i = 0; i < 50; i++) {
            String[] pick = AppCopy.pickRandom(r, 2);
            check(pick.length == 2 && !pick[0].equals(pick[1]), "two distinct random lines");
        }
        Set<String> all = new HashSet<>(java.util.Arrays.asList(AppCopy.pickRandom(r, 99)));
        check(all.size() == AppCopy.RANDOM_LINES.length, "pick is capped at the pool size");

        System.out.println("AppCopyTest OK");
    }
}
