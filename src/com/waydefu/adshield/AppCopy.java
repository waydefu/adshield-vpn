package com.waydefu.adshield;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * House copy: deadpan, literally true statements that still carry a fact (docs/HUMOR_COPY_DRAFT.md).
 * Every claim here must stay true; live numbers are passed in, never invented. Pure Java for JVM tests.
 */
final class AppCopy {
    private AppCopy() {}

    static final String[] VERSION_LINES = {
            "本版本相較於上一版本，具有較新的版本號。",
            "本程式已於所有成功運行本程式的裝置上成功運行。",
            "本專案目前不存在任何尚未被發現的已知問題。",
            "本版本以正式金鑰簽章。之後的版本皆可直接覆蓋更新，前提是之後的版本存在。",
    };

    static String[][] specRows(int ruleCount) {
        return new String[][]{
                {"接管的流量", "僅 DNS 查詢，其餘直接連線"},
                {"第三方相依套件", "0（屬實）"},
                {"遙測上傳", "0（亦屬實）"},
                {"目前規則", ruleCount + " 條"},
                {"背景自動更新", "無。不會主動，也不會被動"},
                {"統計資料", "只存本機，最多 30 日"},
                {"可同時運作的 VPN", "1 個（Android 規定，非本 App 規定）"},
        };
    }

    static final String NOTICE_CODE = "NOTICE // 001";

    static final String[][] NOTICE = {
            {"第 1 條（目的）", "本 App 以本機 VPN 過濾 DNS 查詢，減少廣告與追蹤連線。本條所稱之目的，即為本 App 之目的。"},
            {"第 2 條（YouTube 與 App 內廣告）", "與影片或內容來自同一網域的廣告，本 App 無法分辨，因此一視同仁，一律放行。DNS 只看得到地址，看不到包裹。"},
            {"第 3 條（範圍）", "本 App 只處理「要連去哪裡」。連過去之後做了什麼，不經本 App，本 App 亦無從得知。"},
            {"第 4 條（隱私）", "本 App 不解密 HTTPS、不安裝憑證、不收集遙測、不含第三方 SDK。以上未發生之事項，經查確實均未發生。"},
            {"第 5 條（VPN 權限）", "本 App 需要 VPN 權限，因為本 App 是透過 VPN 運作的。Android 同一時間只允許一個 VPN；開啟其他 VPN 時，本 App 即不再是那一個。"},
            {"第 6 條（誤擋）", "網路出問題時，業界慣例是先懷疑 DNS；本 App 即為 DNS。請先暫停 60 秒；若因此恢復正常，即可確認，請將該網域加入白名單。"},
            {"第 7 條（繞過）", "系統「私人 DNS」設為指定主機名稱、App 自備加密 DNS 或直接連線 IP 時，查詢不會經過本 App。未詢問本 App 者，本 App 無從回答。"},
            {"第 8 條（耗電）", "本 App 的耗電量，等於本 App 實際消耗的電量。主流量不經過本 App，不計入其中。長時間實測完成前，本條不另行提供數字。"},
            {"第 9 條（上游 DNS）", "未被攔截的查詢，轉送至您選擇的上游。選擇加密上游時，連不上即連不上，不會改走未加密的方式。"},
            {"第 10 條（授權）", "本軟體以 MIT 授權、依現狀提供，不附任何明示或默示之擔保。它有數位簽章，但沒有保證書。"},
            {"第 11 條（附則）", "本聲明未盡事宜，依本聲明解釋之。"},
    };

    static final String[] RANDOM_LINES = {
            "被攔截的網域，均已被攔截。未被攔截的，均未被攔截。",
            "本 App 擋不下的廣告，均未被本 App 擋下。",
            "白名單中的網域不會被攔截，這是白名單存在的理由。",
            "暫停 60 秒期間，過濾將暫停 60 秒。",
            "規則只在您按下更新時更新。本 App 不會在半夜偷偷變強。",
            "本 App 不收集任何資料，因此沒有任何資料可以外洩。",
            "攔截成功為 100% 時，代表所有應攔截的查詢均已攔截。",
    };

    /** n distinct lines in random order; n is capped at the pool size. */
    static String[] pickRandom(Random random, int n) {
        List<String> pool = new ArrayList<>(java.util.Arrays.asList(RANDOM_LINES));
        int k = Math.min(n, pool.size());
        String[] out = new String[k];
        for (int i = 0; i < k; i++) out[i] = pool.remove(random.nextInt(pool.size()));
        return out;
    }

    // Second toast lines; the first line keeps the real message.
    static final String TOAST_VPN_DENIED = "沒有 VPN 權限，本 App 只是一個好看的圖示。";
    static final String TOAST_UPDATE_FAILED = "對方已讀不回。現有規則不受影響，照常運作。";
    static final String TOAST_HOT_SWAP = "VPN 全程未中斷。新規則自生效時起生效。";
    static final String TOAST_ROLLBACK = "本次調整旨在改善上次調整所造成的問題。";
    static final String TOAST_RESET = "規則已回到出廠時的狀態，一切發生之前。";
    static final String TOAST_WHITELIST = "此網域已獲赦免，往後查詢一律放行。";

    static final String INSIGHT_CODE = "INSIGHT // 001";
    static final String INSIGHT_FOOTER = "本分析數據屬實，語氣不屬實。";
    static final String INSIGHT_EMPTY = "樣本數為零。本系統不從零筆資料得出結論。";

    /**
     * Rows of {label, text} for the stats "綜合分析結論" card, or one {"", INSIGHT_EMPTY} row without samples.
     *
     * @param blockRate  the already formatted DNS block ratio shown in the stat bar
     * @param topName    provider with the most blocks, or null when there is none
     * @param hourlyBlocked 24 hourly block counts for TODAY, or null for multi-day ranges
     */
    static List<String[]> insight(String period, long blocked, long allowed, String blockRate,
                                  String topName, long topCount, long[] hourlyBlocked,
                                  long writes, long attempts, long failed) {
        List<String[]> rows = new ArrayList<>();
        long total = blocked + allowed;
        if (total <= 0) {
            rows.add(new String[]{"", INSIGHT_EMPTY});
            return rows;
        }
        rows.add(new String[]{"觀察期間", period + "。本期間之資料，均產生於本期間。"});
        rows.add(new String[]{"主要發現", "攔截 " + blocked + " 次、放行 " + allowed + " 次，合計 " + total
                + " 次。經交叉比對，三個數字彼此相符。"});
        rows.add(new String[]{"攔截比例", blockRate + "。其餘查詢經審查後，無罪放行。"});
        if (topName != null && topCount > 0) {
            rows.add(new String[]{"供應商分析", topName + " 以 " + topCount + " 次居首。排名第一者，攔截次數最多。"});
        }
        rows.add(new String[]{"時段分析", hourly(hourlyBlocked)});
        rows.add(new String[]{"攔截成功", success(writes, attempts)});
        rows.add(new String[]{"異常偵測", failed > 0
                ? "失敗 " + failed + " 次。已發現的異常，即為上述 " + failed + " 次。"
                : "失敗 0 次。本系統未發現任何已發現的異常。"});
        rows.add(new String[]{"資料保存", "只存在本機，最多 30 日。第 31 日起，該日資料即不存在。"});
        rows.add(new String[]{"建議行動", "無需操作。如需操作，請自行操作。"});
        rows.add(new String[]{"結論", "DNS 層的工作已經完成。畫面上的廣告是否消失，屬於另一個問題。"});
        return rows;
    }

    private static String hourly(long[] hourlyBlocked) {
        if (hourlyBlocked == null) return "本區間以日為單位。各小時已併入其所屬之日，不另行追究。";
        int peak = 0;
        for (int h = 1; h < hourlyBlocked.length; h++) if (hourlyBlocked[h] > hourlyBlocked[peak]) peak = h;
        if (hourlyBlocked.length == 0 || hourlyBlocked[peak] <= 0) {
            return "本期間沒有攔截，因此也沒有攔截高峰。";
        }
        return "攔截高峰在 " + peak + " 時（" + hourlyBlocked[peak] + " 次）。研判該時段手機有在使用。";
    }

    private static String success(long writes, long attempts) {
        if (attempts <= 0) return "—。沒有應攔截的查詢，因此也沒有未攔截的查詢。";
        if (writes == attempts) return writes + "／" + attempts + "。所有應攔截的查詢，均已攔截。";
        return writes + "／" + attempts + "。其中 " + (attempts - writes) + " 筆未能完成攔截，細項見「統計口徑與細項」。";
    }
}
