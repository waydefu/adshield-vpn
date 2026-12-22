# 3D 核心原型（#26）

把現有首頁的靜態核心 `CoreStaticView` 做成真的立體，走精密儀器風：黑色金屬、硬切邊，光只從細縫、稜線與刻度透出。包含刻度盤、十二段斜切圓環、六角黑曜石、盾牌／電源／暫停符號，以及凹槽裡三層像渾儀的套環。左上固定光源，顏色沿用 `UiPalette`。取代七層的 OBSIDIAN CORE IV 原型（草稿 PR #28，保留為歷史素材，沒有沿用其程式碼或畫面）。

**狀態：等待擁有者看過畫面。** 不屬於 v2.0.0，沒有接到 AdShield 主程式，也不會打包進 AdShield APK。

上排：關閉、啟動中、啟動後沒等到確認；下排：保護中、暫停、錯誤。

![各狀態](../../docs/design/core-3d/states.jpg)

![啟動過程](../../docs/design/core-3d/start-sequence.jpg)

## 狀態

| 狀態 | 圓環 | 套環 | 寶石 |
| :--- | :--- | :--- | :--- |
| 關閉 | 全暗，頂端兩段沉入底座形成缺口 | 平放 | 灰、電源符號 |
| 啟動中 | 由下往上充銀光，**缺口保持打開** | 底板打開，三層各繞一軸翻轉；3 秒沒有確認就停在張開的姿勢 | 微升、電源符號 |
| 保護中 | 頂端兩段升起合上，全環轉綠 | 轉回平放，底板關上，齒輪環前進一齒卡定 | 升起、旋轉 60°、盾牌 |
| 暫停 | 間隔六段亮琥珀色，其餘半沉 | 平放 | 琥珀色、暫停符號 |
| 錯誤 | 缺口打開，兩側各一段亮紅燈 | 轉回平放 | 灰、電源符號、短促晃動 |

只有收到系統確認（`ACTIVE`）才會合上圓環並轉綠。啟動中用銀色，不會提前顯示成已保護。狀態光看形狀就能分辨，不依賴顏色。

## 結構

- `shader/core3d.frag`：唯一的著色器。SDF 光線步進，一次畫完，沒有貼圖、FBO 或後製。輸出帶透明度，能疊在 App 背景上。移動時每像素 1 個取樣，靜止的最後一幀 4 個。
- `src/.../Core3dMotion.java`：純 Java 彈簧模型。切換狀態只改目標值，所以任何時刻打斷都連續，停下後不再變動。
- `src/.../Core3dView.java`：`TextureView` 加專用 GL 執行緒。穩定後不排任何一幀；離開畫面就銷毀 GL context。
- `app/`：獨立試裝 App（`com.waydefu.adshield.core3d`，無權限），顯示幀間隔統計，可對照靜態版。
- `web/`：同一份著色器的瀏覽器版。`motion.js` 由 `test/parity.mjs` 與 Java 版逐幀比對。

以下情況顯示 `CoreStaticView`：系統關閉動畫、裝置沒有 OpenGL ES 3.0、著色器或 EGL 失敗、第一幀完成前、GL 已銷毀時。

## 建置與測試

```bash
ANDROID_HOME=/path/to/sdk prototype/core-3d/build.sh           # 測試 + 試裝 APK
node prototype/core-3d/tools/capture.mjs <輸出資料夾> states     # 截圖（start|stop|pause|error 輸出連續畫面）
```

瀏覽器版：在 `prototype/core-3d` 啟動任一靜態伺服器後開 `web/index.html`。

## 量測

| 項目 | 結果 |
| :--- | :--- |
| 併入 AdShield 的簽章 APK 增量（同機、同工具鏈、測試金鑰） | **+12,353 B**（132,424 → 144,777 B，簽章會補齊到 4 KB，補齊前為 +11,569 B；`main` `19e5435`；尚未接上首頁） |
| 著色器去註解後 | 10,319 B，壓縮約 3.8 KB |
| 目標／硬上限 | 增量 ≤12 KB（內部目標，**目前略為超出**，整合時要再縮）／APK 153,600 B |
| 繪製負擔（Chromium 軟體繪圖、540×540，只看相對差異） | 靜止 89 ms、翻轉 93 ms；上一版圓潤造型 73 ms |

## 未驗證（NOT VERIFIED）

F8 Ultra 上的著色器編譯、幀時間、GPU 記憶體、溫度、耗電、PSS，Android 8–16 相容性，`TextureView` 與 Activity 生命週期。截圖來自 Chromium 軟體繪圖，不能當作效能證據。
