# 規則覆蓋測試集

#38 用的凍結測試集：同一批主機名稱，比較 rc11 規則與目前規則。`test/CoverageTest.java` 用 App 自己的 `BlocklistEngine` 比對，由 `build.sh` 和 CI 執行。

這裡數的是**主機名稱**，不是廣告數，也不是攔截率。

## 檔案

- `hosts.tsv`：以 Tab 分隔，欄位為 `set`、`expect`、`host`、`flow`、`seen_on`、`date`、`reason`。
- `rules-rc11.txt`：rc11 內建規則的原樣副本，作為固定對照。不要修改。

| set | 內容 |
|---|---|
| `dev` | 台灣新聞、部落格、論壇的首頁與一篇內文。挑規則時看得到 |
| `normal` | 登入、支付、購物、推播、遊戲、LINE、論壇等正常流程 |
| `holdout` | 另外 9 個網站。規則定稿後才打開 |

| expect | 意思 |
|---|---|
| `block` | 廣告、追蹤或量測專用主機 |
| `allow` | 內容或功能需要，不可擋 |
| `undecided` | 只看主機名稱無法判定：共用雲端、廣告與內容同主機、同意視窗、防詐檢查、網站自己的量測。不擋，也不計分 |

## 收集方式

2026-12-22 用 Chromium 以手機尺寸、未登入狀態開啟公開網頁並捲動，記錄頁面請求的主機。不點廣告、不送表單。每次造訪隨機產生或帶有連線位置的子網域，已改記為上層名稱。`seen_on` 寫 `not captured` 的是手動加入的已知服務主機。

標籤由人工規則判定，再於本機與 EasyList、EasyPrivacy 交叉檢查。本目錄沒有複製那些清單。

## 第一批結果（rc11 → `2026.12.22-b1`）

| set | 命中／應擋 | 誤擋／應放行 | 無法判定而被擋 |
|---|---|---|---|
| `dev` | 206 → 317／467 | 0 → 0／81 | 0 → 0／61 |
| `normal` | 27 → 32／32 | 0 → 0／108 | 0 → 0／28 |
| `holdout` | 118 → 180／215 | 0 → 0／67 | 0 → 0／49 |

打開 `holdout` 後只收窄過規則：LikR 也負責網站推播訂閱，所以從整個網域改為只擋追蹤用主機。

## 限制

- Dcard、Mobile01、ETtoday、momo、104 拒絕自動瀏覽，沒有網頁資料。
- 沒有 App 內流量。LINE、遊戲 App 與 Android 推播要在實機上測。
- 與內容同主機的廣告（例如 YouTube、Facebook）無法用 DNS 分開。
- 使用私人 DNS、安全 DNS 或固定 IP 的請求不會經過本機 DNS。
- 收集地點的連線不在台灣，看到的廣告商組合可能與台灣不同。

## 新增一批規則

1. 先用新的網站建立新的 `holdout`。這一份已經看過，下一批只能當 `dev`。
2. 每條新規則都要對應到 `hosts.tsv` 裡至少一個 `block` 主機，否則測試失敗。
3. 同步 `rules/rules.txt`、`res/raw/blocklist.txt`、`rules/manifest.json` 與 `BlocklistEngine.BUILTIN_VERSION`。
4. 列出剩餘漏擋：

```bash
java -cp build/test_classes:build/classes CoverageTest rules/coverage res/raw/blocklist.txt --misses
```
