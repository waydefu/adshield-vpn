# AdShield

[![CI](https://github.com/waydefu/adshield-vpn/actions/workflows/ci.yml/badge.svg)](https://github.com/waydefu/adshield-vpn/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/waydefu/adshield-vpn)](https://github.com/waydefu/adshield-vpn/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-10B981.svg)](LICENSE)

Android 本機 **DNS-only VPN** 廣告與隱私防護 App，零第三方執行期依賴、零遙測。目前版本為 `2.0.0-rc14`；正式版 `v2.0.0` 待實機驗收，進度見 [#10](https://github.com/waydefu/adshield-vpn/issues/10)。

*Local DNS-only VPN ad and privacy blocker for Android, with no third-party runtime dependencies.*

---

## 核心特色 / Features

- **DNS-only 分流（Split Routing）**
  - 只把虛擬 DNS IP（IPv4 `10.111.222.2/32` 與 IPv6 `fd00:1:fd00:1:fd00:1:fd00:2/128`）導進本機 TUN 介面，**不接管 `0.0.0.0/0` 主流量**。
  - 所有圖片、影片、聊天、遊戲主流量完全直連外網；待機時核心阻塞等待，零背景輪詢。
- **強化 DNS 核心（IPv4/IPv6 + 快取 + CNAME + 上游 TCP + 加密 DoT/DoH）**
  - 原生 RFC 1035 / 6891 / 7858 / 8484 實作：有界 512 筆 LRU TTL 快取（含負向快取上限與 EDNS OPT 保留）、並發查詢合併、受保護 Socket 上游 TCP fallback、CNAME 偽裝鏈過濾（嚴守白名單優先）。
  - 支援平台原生 TLS **DoT**（Cloudflare / Google / 自訂 `IP:Port#Hostname`）與 **DoH** 上游，直連 IP 防迴圈，加密失敗時**絕不默默回退明文**。
- **精選規則、手動更新與原生統計頁**
  - 內建 **432 條**精選結構化規則（帶供應商／分類／區域標記，零冗餘子網域），支援**手動檢查 HTTPS 更新、SHA-256 校驗、不中斷 VPN 熱切換、上一版回退與恢復內建**（零背景自動更新）。
  - 原生 Android `Canvas` 統計頁（無第三方圖表庫）：廣告聯盟／供應商與分類雙環形圖、今日每小時／近 7 日／近 30 日趨勢、Top 10 排行、30 天有界本機原子摘要與點選篩選。
  - 「攔截成功」（規則執行成功率，首頁與統計頁第四格，正常應為 100%）：成功寫入本機 TUN 的規則攔截回應數 ÷ 應執行的規則攔截數（原始查詢粒度，無樣本顯示「—」）。只代表本機回應寫入成功，不是廣告攔截率；定義見 [STATS_MODEL.md](docs/STATS_MODEL.md#8-rule-block-execution-rate-w57)。
- **完整日常控制與零遙測**
  - 一鍵總開關、**快速設定磁貼**、**暫停 60 秒**、**三模式防護範圍（全機／多 App 排除／單 App）**、分類開關、可選 DoH 繞道網域防護、自訂黑白名單匯入／匯出（剪貼簿或檔案，先預覽再套用，上限 5,000 個網域）。
  - 100% 本機執行，無第三方 SDK、無 CA 安裝、無 HTTPS MITM、無遙測上傳。詳見 [文件索引](docs/INDEX.md)。

---

## 下載安裝 / Download & Install

1. 前往 [**Releases**](https://github.com/waydefu/adshield-vpn/releases) 下載 `AdShield-vX.Y.Z.apk`。自 `2.0.0-rc6` 起以正式金鑰簽章，之後的版本可直接覆蓋更新；更早的版本需先解除安裝（見下方〈簽章與升級〉）。
2. 在 Android 手機安裝 APK（最低 API 26／Android 8.0。Android 8–16 實機矩陣待驗收）。
3. 打開 **AdShield** → 點擊中央核心 → 允許系統 VPN 連線權限即可生效。

### 注意事項 / Tips

- **系統「私人 DNS」**：若 Android 系統設定中的「私人 DNS」設為指定主機名稱（DoT），系統可能會繞過本機 VPN 的 DNS 攔截；請先將系統私人 DNS 設為 **關閉**（App 內也會自動偵測提示）。
- **防背景被殺（MIUI / HyperOS / ColorOS 等）**：建議在應用程式資訊中將省電策略設為 **「無限制」**。
- **不能擋哪些廣告？**：與所有 DNS 攔截工具相同，若 App 把廣告與正片混在完全相同的網域（例如 YouTube 串流內插廣告），DNS 層無法分離攔截。

---

## 本機編譯 / Build from Source

只需 **JDK 11+** 與 **Android SDK（API 34+）**，不依賴 Gradle，即可編譯與執行單元測試：

```bash
export ANDROID_HOME=/path/to/android-sdk
./build.sh
```

編譯腳本會依序完成：
1. `aapt2` 資源編譯與連結
2. `javac` 編譯主程式
3. 執行 10 組 JVM 測試（含並發、取消與 TLS loopback）和 `RuleMatchBenchmark`
4. `d8` 轉譯為 `classes.dex`
5. `zipalign` 對齊、`apksigner` v2／v3 簽章驗證，並在 `build/APK-INFO.txt` 記錄套件、版本與憑證 SHA-256

### 簽章與升級 / Signing & Upgrades

- 預設金鑰位於 `${XDG_CONFIG_HOME:-$HOME/.config}/adshield-vpn/local-signing.keystore`。首次建置以目錄 `700`、金鑰 `600` 建立，後續建置沿用同一檔案。請備份金鑰並保存在 Git 與 `build/` 之外。
- 如果舊版的 `build/debug.keystore` 仍在，先將舊金鑰移出 `build/`。若其憑證與已安裝版本相符，可透過 `KEYSTORE_PATH` 沿用原簽章。
- 自訂金鑰可用 `KEYSTORE_PATH`、`KEY_ALIAS`、`KEYSTORE_PASS`、`KEY_PASS`。定期建置可設 `REQUIRE_EXISTING_KEYSTORE=1` 及 `EXPECTED_CERT_SHA256=<64 位十六進位指紋>`，讓缺少金鑰或指紋不符的建置直接失敗。
- 原地升級需要同套件、相容簽章與遞增的發布版本碼。`v1.0.2`、`2.0.0-rc1`、`2.0.0-rc2`、`2.0.0-rc3`、`2.0.0-rc4`、`2.0.0-rc5`、`2.0.0-rc6`、`2.0.0-rc7`、`2.0.0-rc8`、`2.0.0-rc9`、`2.0.0-rc10`、`2.0.0-rc11`、`2.0.0-rc12`、`2.0.0-rc13`、`2.0.0-rc14` 的 `versionCode` 分別為 `3`、`4`、`5`、`6`、`7`、`8`、`9`、`10`、`11`、`12`、`13`、`14`、`15`、`16`、`17`。`2.0.0-rc6` 起改用正式金鑰，與先前的本機或 CI 暫時金鑰不同，從舊版改裝需先匯出黑白名單、解除安裝再安裝。若舊 APK 使用已遺失的臨時金鑰，請先匯出自訂黑白名單，再由使用者解除安裝、重新安裝並匯入。解除安裝會刪除其他本機設定與統計；如仍有原金鑰，可保留簽章路徑並驗證原地升級。
- GitHub 正式發行要求 `RELEASE_KEYSTORE_B64` 與 W6 驗收證據。維護者以 `scripts/new-release-key.sh` 產生正式金鑰並寫入 Actions secrets（密碼只在終端機輸入，不落地）。有設定 `RELEASE_CERT_SHA256` 時會比對指紋。發行附 `APK-INFO.txt` 與 `SHA256SUMS.txt`。`ci-debug` 預覽使用暫時的簽章身分，請以同一持久化金鑰產出的 APK 驗收後續升級。

---

## 專案結構 / Project Layout

```text
.
├── AndroidManifest.xml
├── build.sh                                # 零 Gradle 編譯、測試與簽章腳本
├── res/
│   ├── drawable/                           # 向量圖示（分頁、App 圖示）
│   ├── font/                               # Manrope 子集字型（SIL OFL 1.1）
│   ├── raw/blocklist.txt                   # 內建精選廣告網域規則
│   ├── raw/manrope_ofl.txt                 # Manrope 字型授權（隨 APK 發佈）
│   └── values/                             # 字串與 AMOLED 深色主題
├── rules/                                  # 手動更新用的規則與 manifest（SHA-256）
├── scripts/verify-ga.py                    # 正式發行與 APK 容量檢查
├── src/com/waydefu/adshield/
│   ├── AdShieldVpnService.java             # DNS-only VpnService 核心引擎
│   ├── AdShieldTileService.java            # 系統快速設定磁貼
│   ├── BlocklistEngine.java                # O(depth) 後綴匹配與黑白名單持久化
│   ├── UserLists.java                      # 自訂黑白名單、匯入上限與預覽
│   ├── RuleUpdateManager.java              # 手動 HTTPS 規則更新、校驗與回退
│   ├── DnsPacket.java                      # IPv4/IPv6 UDP + RFC 1035 DNS 編解碼
│   ├── DnsCache.java                       # 有界 DNS TTL 快取
│   ├── DnsResolutionCoordinator.java       # 依世代隔離查詢合併與快取寫入
│   ├── UpstreamDnsResolver.java            # UDP／TCP／DoT／DoH 上游
│   ├── VpnStateStore.java                  # 執行狀態、計數與即時查詢紀錄
│   ├── StatsHistoryStore.java              # 有界本機歷史與排名摘要
│   ├── MainActivity.java                   # 核心／分析／設定三分頁主介面
│   ├── Core3dView.java、Core3dMotion.java  # 首頁 3D 核心（OpenGL ES 3.0）與動作模型
│   ├── CoreStaticView.java                 # 3D 無法使用時的靜態核心（Canvas）
│   ├── DonutChartView.java、TrendBarChartView.java  # 原生 Canvas 圖表
│   └── UiPalette.java、UiType.java         # 色彩 token 與字型層級
└── test/                                   # 15 組 JVM 測試、規則匹配基準與發行檢查
```

---

## 參與貢獻 / Contributing

歡迎透過 [Issues](https://github.com/waydefu/adshield-vpn/issues) 回報誤擋、補充廣告網域或提交 PR，詳見 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 授權 / License

本專案以 [MIT License](LICENSE) 開源釋出。內建的 Manrope 字型子集採 [SIL Open Font License 1.1](res/raw/manrope_ofl.txt)，來源與重製方式見 [docs/third_party](docs/third_party/README.md)。
