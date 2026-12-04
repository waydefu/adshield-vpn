# AdShield

[![CI](https://github.com/waydefu/adshield-vpn/actions/workflows/ci.yml/badge.svg)](https://github.com/waydefu/adshield-vpn/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/waydefu/adshield-vpn)](https://github.com/waydefu/adshield-vpn/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-10B981.svg)](LICENSE)

極輕量、零第三方依賴、超低耗電的 Android 本機 **DNS-only VPN** 廣告與隱私防護 App（`2.0.0-rc1` APK 約 **89 KiB**，嚴格控制在 100 KB 內）。  
*Ultra-lightweight (<100 KB), zero-dependency, DNS-only local VPN ad & privacy blocker for Android.*

---

## 核心特色 / Features

- **近乎零耗電（DNS-only Split Routing）**
  - 只把虛擬 DNS IP（IPv4 `10.111.222.2/32` 與 IPv6 `fd00:1:fd00:1:fd00:1:fd00:2/128`）導進本機 TUN 介面，**不接管 `0.0.0.0/0` 主流量**。
  - 所有圖片、影片、聊天、遊戲主流量完全直連外網；待機時核心阻塞等待，零背景輪詢。
- **強化 DNS 核心（IPv4/IPv6 + 快取 + CNAME + 上游 TCP + 加密 DoT/DoH）**
  - 原生 RFC 1035 / 6891 / 7858 / 8484 實作：有界 512 筆 LRU TTL 快取（含負向快取上限與 EDNS OPT 保留）、並發查詢合併、受保護 Socket 上游 TCP fallback、CNAME 偽裝鏈過濾（嚴守白名單優先）。
  - 支援平台原生 TLS **DoT**（Cloudflare / Google / 自訂 `IP:Port#Hostname`）與 **DoH** 上游，直連 IP 防迴圈，加密失敗時**絕不默默回退明文**。
- **精選規則、手動更新與原生統計頁**
  - 內建 **346 條**精選結構化規則（帶供應商／分類／區域標記，零冗餘子網域），支援**手動檢查 HTTPS 更新、SHA-256 校驗、不中斷 VPN 熱切換、上一版回退與恢復內建**（零背景自動更新）。
  - 原生 Android `Canvas` 統計頁（無第三方圖表庫）：廣告聯盟／供應商與分類雙環形圖、今日每小時／近 7 日／近 30 日趨勢、Top 10 排行、30 天有界本機原子摘要與點選篩選。
- **完整日常控制與零遙測**
  - 一鍵總開關、**快速設定磁貼**、**暫停 60 秒**、**三模式防護範圍（全機／多 App 排除／單 App）**、分類開關、可選 DoH 繞道網域防護、剪貼簿自訂黑白名單匯入／匯出。
  - 100% 本機執行，無第三方 SDK、無 CA 安裝、無 HTTPS MITM、無遙測上傳。詳見 [文件索引](docs/INDEX.md)。

---

## 下載安裝 / Download & Install

1. 前往 [**Releases**](https://github.com/waydefu/adshield-vpn/releases) 下載最新版本的 `AdShield-vX.Y.Z.apk`。
2. 在 Android 手機安裝 APK（支援 Android 8.0 / API 26 以上，實測支援至 Android 16）。
3. 打開 **AdShield** → 點擊中央電源按鈕 → 允許系統 VPN 連線權限即可生效。

### 注意事項 / Tips

- **系統「私人 DNS」**：若 Android 系統設定中的「私人 DNS」設為指定主機名稱（DoT），系統可能會繞過本機 VPN 的 DNS 攔截；請先將系統私人 DNS 設為 **關閉**（App 內也會自動偵測提示）。
- **防背景被殺（MIUI / HyperOS / ColorOS 等）**：建議在應用程式資訊中將省電策略設為 **「無限制」**。
- **不能擋哪些廣告？**：與所有 DNS 攔截工具相同，若 App 把廣告與正片混在完全相同的網域（例如 YouTube 串流內插廣告），DNS 層無法分離攔截。

---

## 本機編譯 / Build from Source

只需 **JDK 11+** 與 **Android SDK（API 34+）**，不依賴 Gradle，數秒即可編譯與執行單元測試：

```bash
export ANDROID_HOME=/path/to/android-sdk
./build.sh
```

編譯腳本會依序完成：
1. `aapt2` 資源編譯與連結
2. `javac` 編譯主程式
3. 執行純 JVM 單元測試（`DnsPacketTest` + `BlocklistTest`）
4. `d8` 轉譯為 `classes.dex`
5. `zipalign` 對齊與 `apksigner` 簽章驗證

如需自訂簽章金鑰，可透過環境變數指定：

```bash
KEYSTORE_PATH=/path/to/release.keystore \
KEY_ALIAS=adshield \
KEYSTORE_PASS=... \
KEY_PASS=... \
APK_OUTPUT=build/AdShield-release.apk \
./build.sh
```

---

## 專案結構 / Project Layout

```text
.
├── AndroidManifest.xml
├── build.sh                                # 跨平台零 Gradle 編譯與測試腳本
├── res/
│   ├── drawable/                           # 向量圖示
│   ├── raw/blocklist.txt                   # 內建精選廣告網域規則
│   └── values/                             # 字串與 AMOLED 深色主題
├── src/com/waydefu/adshield/
│   ├── AdShieldVpnService.java             # DNS-only VpnService 核心引擎
│   ├── AdShieldTileService.java            # 系統快速設定磁貼
│   ├── BlocklistEngine.java                # O(depth) 後綴匹配與黑白名單持久化
│   ├── DnsPacket.java                      # IPv4/IPv6 UDP + RFC 1035 DNS 編解碼
│   ├── MainActivity.java                   # AMOLED 深色主介面
│   └── VpnStateStore.java                  # 執行狀態與即時查詢紀錄
└── test/
    ├── DnsPacketTest.java                  # 封包解析、NXDOMAIN 與校驗和單元測試
    └── BlocklistTest.java                  # 規則正規化、命中與防誤殺回歸測試
```

---

## 參與貢獻 / Contributing

歡迎透過 [Issues](https://github.com/waydefu/adshield-vpn/issues) 回報誤擋、補充廣告網域或提交 PR，詳見 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 授權 / License

本專案以 [MIT License](LICENSE) 開源釋出。
