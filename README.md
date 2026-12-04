# AdShield

[![CI](https://github.com/waydefu/adshield-vpn/actions/workflows/ci.yml/badge.svg)](https://github.com/waydefu/adshield-vpn/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/waydefu/adshield-vpn)](https://github.com/waydefu/adshield-vpn/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-10B981.svg)](LICENSE)

極輕量、零第三方依賴、超低耗電的 Android 本機 **DNS-only VPN** 廣告攔截 App（APK 約 **41 KB**）。  
*Ultra-lightweight (~41 KB), zero-dependency, DNS-only local VPN ad blocker for Android.*

---

## 核心特色 / Features

- **近乎零耗電（DNS-only Split Routing）**
  - 只把虛擬 DNS IP（IPv4 `10.111.222.2/32` 與 IPv6 `fd00:1:fd00:1:fd00:1:fd00:2/128`）導進本機 TUN 介面，**不接管 `0.0.0.0/0` 主流量**。
  - 所有圖片、影片、聊天、遊戲主流量完全直連外網；待機時核心阻塞等待，CPU 佔用率接近 `0%`。
- **完整雙堆疊攔截（IPv4 + IPv6）**
  - 原生實作 RFC 1035 DNS 解析與 IPv4/IPv6 UDP 封包組裝，攔截網域即時回傳 `NXDOMAIN`（免等待連線逾時），並有效防止 IPv6 DNS 繞道外洩。
- **零追蹤、零第三方 SDK、完全可稽核**
  - 純 Android Platform SDK Java 編寫，無任何第三方函式庫、無遠端後台、無遙測上傳；上游僅直連標準公開 DNS（`1.1.1.1`，備援 `8.8.8.8`）。
- **日常實用控制**
  - 一鍵總開關 + **快速設定磁貼（Quick Settings Tile）**
  - **暫停 60 秒**（倒數自動恢復，方便臨時觀看激勵／獎勵廣告）
  - **全機攔截 / 僅攔截指定 App**（可輸入單一 Android Package Name）
  - **即時 DNS 查詢紀錄**（點選任一網域即可一鍵加入白名單或黑名單）
  - 內建 **288+ 條**精選規則（涵蓋 Google AdMob/DoubleClick、常見手遊廣告聯盟、亞洲／台灣聯播網、常見追蹤器與系統廣告，刻意排除登入與深連結網域降低誤殺）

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
