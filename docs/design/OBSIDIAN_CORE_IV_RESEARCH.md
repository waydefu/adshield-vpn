# OBSIDIAN CORE IV — 視覺研究與可播放原型（#26 階段 A + B）

> 狀態：**階段 B 原型完成，等待使用者視覺裁決**。未進入階段 C（三分頁整合），AdShield 主程式與 APK 未改動。
> 本文件、原型程式與渲染圖均為本 repo 原創；未收錄任何第三方程式碼、Shader、素材、音樂、截圖或動畫編排。

## 0. 結論先行

| 項目 | 結果 |
| :--- | :--- |
| 七層空間結構 | 七層各有獨立 Z、厚度、材質、運動軸；組裝態與爆炸剖視均可辨識（§4、圖 1）。 |
| 機械解鎖 | 轉子步進＋急停回彈、虹膜葉片錯峰閉合＋過衝、栓鎖撞入、鎖芯點亮；**只有系統確認 ACTIVE 才完成閉鎖**（§5、§6）。 |
| 渲染 | GLES 3.0 + GLSL ES 3.00：SDF raymarch 實體層（寫入深度）+ 實例化緞帶網格（深度測試）+ 晶體折射 + 軟陰影/AO + GGX/Fresnel + HDR Bloom + DoF + ACES（§7）。純 Java、零第三方依賴、零 NDK。 |
| 與 HaloFlux 的差距 | **立體感、遮擋、材質、機械動作明顯超過**；**畫面資訊密度與滿版構圖仍不及**（HUD 面板密度、光絲場覆蓋）。是否達「最低標準」由使用者裁決，代理不自評為合格（§9）。 |
| APK 增量 | 見 §8；CI 實測數字由 `prototype` workflow 產出。 |
| 實機 | F8 Ultra 幀時間、120 Hz、GPU 記憶體、溫度、耗電：**NOT VERIFIED**（使用者手動安裝實測）。 |

## 1. 參考來源、版本與授權

| 參考 | 來源與版本 | 授權（已核實） | 採用 | 排除 |
| :--- | :--- | :--- | :--- | :--- |
| HaloFlux | `Ryder191/haloflux` HEAD `46c8a0a5ccc11e8d815508696d282474fbd70fb2`（2026-11-22） | `7709cd2`（2026-10-21）為 MIT；`5c1992a`（2026-10-26）起改 **PolyForm Noncommercial 1.0.0**，另聲明音像設計著作權；`1ba39a3`（2026-11-09）要求社群分享須附連結 | 僅作「最低視覺標準」與通用原理：非均勻節拍、步進停頓、對數縮放運鏡、多層光絲疊加、低解析發光緩衝 | 全部程式碼、畫面構成、配色、HUD 文案、音樂、動畫編排（含早期 MIT 版本，亦不引用） |
| 0mix（0b5vr） | `0b5vr/0mix` `0cc313018e8b979396ce72586a98e4377cb40bea`（2023-07-08） | **CC BY-NC 4.0**（與本 repo 不相容的前提下處理） | 通用原理：解析幾何 + GGX/Fresnel、深度遮擋、DoF、Bloom、時間軸驅動 | 全部 Shader/程式碼、場景、音樂、時間軸、deferred/path tracing 整條管線 |
| Orbit Loom | `maherbhatt.me/lab/orbit-loom` | **NOT VERIFIED**：本工作環境對該網域為 proxy 403 / DNS ENOTFOUND，未能讀取原始碼、授權或畫面 | 只依 #26 文字描述的概念：多軸參數化編織光帶、透明多面體晶體、局部 Bloom | 無任何程式碼或畫面可參考；若使用者能提供可存取來源，需補研究 |

擷取參考畫面只作私下比對，存於工作階段暫存區，**不提交、不散佈**。

## 2. 0mix 第二節與第四節（作者時間軸逐段定位）

時間依 `src/automaton.json` labels，140 BPM（1 beat = 0.42857 s）。Deck A/B 場景索引對應 `src/scene.ts` 的 `scenesA` / `scenesB`。

| 段落 | Beats | 時間碼 | Deck A（主場景） | Deck B（線框/疊層） |
| :--- | :--- | :--- | :--- | :--- |
| 第二節 | 196 (`bass2`) → 516 (`kick3`) | 1:24.00 → 3:41.14 | 1:24.00 Icosahedron → 1:27.52 OBSVRLogo → 1:30.39 Icosahedron → 1:34.63 Sponge → **1:37.71 Section2Scene** → 1:52.71 Rie → 2:05.14 — → 2:17.14 ParticlesRing → 2:18.86 — → 2:44.57 Rie → 2:46.29 Trails → 2:50.60 PillarGrid → 2:53.63 MetalCube → 2:55.29 PinArray → 3:00.00 WormTunnel → 3:03.71 Icosahedron → 3:06.86 Trails → 3:13.71 — → 3:39.43 Section3Scene | 1:24.00 LineRings → 1:37.71 LineTriTunnel → 1:51.31 Kansokusha → 2:19.29 — → 2:46.71 LineWave → 3:14.14 — → 3:40.71 NoisePlane |
| 第四節 | 708 (`arp4`) → 1026 | 5:03.43 → 7:19.71 | 5:03.43 — → 5:06.86 Fluid → 5:10.29 PillarGrid → 5:13.71 Keyboard → 5:17.14 Icosahedron → 5:20.57 Sponge → 5:24.00 Ink → 5:27.43 WormTunnel → 5:30.86 — → 5:58.29 OctreeTunnel → 6:12.00 Truchet → 6:17.14 SevenSeg → 6:18.86 Truchet → 6:24.00 Moon → 6:25.71 — → 6:51.43 WormTunnel → 6:53.14 PinArray → 6:56.57 MetalCube → 7:00.00 Metaball → 7:03.43 PillarGrid → 7:06.86 Sponge → 7:13.71 OBSVRLogo | 5:03.43 Kansokusha → 5:29.14 LineWave → 5:30.86 Plexus → 5:56.57 OBSVRLogoB → 5:58.29 LineTriTunnel → 6:24.43 NoisePlane → 6:25.71 Kansokusha → 6:51.86 NoisePlane → 7:06.86 OBSVRLogoB |

- 第二節不等於 `Section2Scene`：該類只佔 1:37.71–1:52.71 約 15 s；整段是十餘個場景與 B deck 疊層的輪替。
- 第四節沒有 `Section4Scene`；它是快速場景切換（約 3.4 s 一換）＋多段無主場景只留 B deck 的呼吸段。
- **實際影像比對 NOT VERIFIED**：展示站 `0b5vr.com` 在本環境不可達，未建置本地版本錄影；上表為時間軸與原始碼證據，不冒稱已看過對應畫面。

**取用的通用原理**：金屬解析幾何在暗場中只靠高光與反射成形 → 本原型 L1/L3/L6 的暗金屬 + 前置反射卡；節拍切換與「呼吸段」→ 啟動時的步進/停頓；DoF + Bloom 局部化。**不取**：整段多場景輪替（AdShield 是工具，不是 demo）。

## 3. HaloFlux 技術拆解（最低標準的具體含義）

Canvas2D 2.5D；不規則節拍 PATTERN 驅動；環的轉動是帶停頓的 eased step；7 段鏡頭以對數縮放推進並在高潮拉遠；5 層光絲以 additive 疊加；低解析度發光緩衝重用；預渲染 sprite；DPR ≤ 2；行動版降低密度。

私下並排比對（不提交）的觀察：

- HaloFlux 強項：**滿版高密度**（HUD 資料面板嵌在環內、光絲場鋪滿畫面上半）、強節奏感。
- HaloFlux 弱項：本質是 2D 圖層疊加，沒有真實厚度、遮擋與材質；所謂深度是縮放與透明度。
- 本原型：有真實 3D（厚度/遮擋/反射/折射/景深），但物件只佔畫面中段，四周大量純黑；HUD 只有一圈刻度、進度弧與資料條。**密度差距是目前最主要的視覺風險**（§9 列出補強方案）。

## 4. 七層規格（原創設計）

圖 1：七層爆炸剖視（原型實際渲染，ACTIVE 狀態）

![七層爆炸剖視](obsidian-core-iv/exploded-seven-layers.jpg)

| 層 | 組裝 Z / 爆炸 Z | 幾何與厚度 | 材質 | 運動 |
| :--- | :--- | :--- | :--- | :--- |
| L1 底座 | −1.30 / −3.50 | 盤 r 0–1.98、厚 0.15、中央凹碟、三道車削溝、18 道徑向肋；6 支柱（帶上下套環）連到 L3 | 深色陽極金屬，同心拉絲變化粗糙度 | 靜止；承受 L3 的投影 |
| L2 電路層 | −0.90 / −2.40 | 環形板 r 0.48–1.52、厚 0.032；8 個凸起節點 | 煙燻陶瓷（介電質）＋發光走線 | 脈衝沿徑向傳遞；等待確認時呼吸 |
| L3 機械轉子 | −0.45 / −1.35 | 主環 R1.3 截面 0.30×0.20，48 齒、上槽、3 個驅動塊；反轉環 R0.88 帶 12 窗 | 緞面銀 / 槍灰，槽口發光 | 主環步進（0.52 → 1.05 → 加速 → 3.665 rad 急停 + 阻尼回彈）；反環反向 outExpo |
| L4 晶體核心 | 0.00 / −0.20 | 八面體 ∩ 十二面切面寶石，Z 向拉長 | 折射 IOR 1.65（內部二次行進 + 出射再追蹤）、Fresnel 反射、內部輝光、切面邊高光 | 聚合（縮到 0.6）→ outBack 釋放到 1.1 → 1.0；自旋、傾斜 |
| L5 編織光帶 | 0.00 / 0.75 | 10 條實例化緞帶（各 161 段），多軸傾斜、徑向＋軸向編織、扭轉副法線 | Additive，緞帶剖面 + 中心絲 + 流動短劃 | 從晶體向外展開；流速隨狀態；**與實體層深度測試，會被前景遮擋** |
| L6 鎖定機構 | 0.42 / 1.75 | 鈦外殼 R1.24；4 栓鎖通道；4 栓（含鎖芯帽）；6 片月牙虹膜刃（各自樞軸、Z 疊 0.011） | 鈦 / 拋光栓 / 光面黑曜刃 | 葉片錯峰 40 ms 閉合、過衝 1.12 → 0.95 → 1.0；栓 inCubic 撞入 1.12 → 0.97 → 1.0；鎖芯點亮 |
| L7 玻璃 HUD | 0.82 / 2.80 | 解析平面玻璃 + 程序化 HUD：120 刻度、掃描高光、進度弧、微資料條、十字線 | 玻璃邊緣高光 + 疊加 | 掃光、HUD 填滿；錯誤時抖動 |

遮擋關係：實體層全部在同一 SDF 場景內行進，互相遮擋與投影；L5 為網格，`gl_FragDepth` 與 L5 投影矩陣一致，故 L5 會被 L6/L3 擋住、也會擋住 L4 背面（看爆炸圖 L5 與 L4、L6 的前後）。L7 為解析平面，以場景深度做前後判斷。

## 5. 動畫編排（原創時間軸 `prototype/obsidian-core/assets/timeline.json`）

圖 2：啟動序列（系統在 1.9 s 才確認 ACTIVE）

![啟動序列](obsidian-core-iv/start-sequence.jpg)

| 時間 | 事件（多軌錯開，非同步勻速） |
| :--- | :--- |
| 0.00–0.35 | 暗部喚醒（wake outExpo）；鏡頭自 az −46°/el 40°/d 8.4 開始推進 |
| 0.25–1.30 | 掃描平面自 L1 掃到 L7，接觸處出現輪廓光；L2 走線點亮、脈衝外傳 |
| 0.55–1.15 | 轉子兩段步進（outBack 急停帶輕微過衝），中間停頓 |
| 0.90–1.55 | 虹膜開始收；晶體收縮聚合（inOutCubic） |
| **1.55** | **Hold：未收到系統確認就停在這裡**（節點/晶體輕微呼吸，表示等待）；不以固定延遲阻擋防護啟動 |
| 確認後 →1.75 | 轉子 inCubic 加速 → outElastic 阻尼急停在鎖定角 |
| 1.55–2.12 | 六片虹膜錯峰 40 ms 閉合、過衝與回彈 |
| 1.75–2.15 | 四栓撞入、過衝回彈；1.88–2.02 鎖芯點亮 |
| 1.75–2.10 | 晶體 outBack 釋放、能量釋放閃光、光帶展開、玻璃掃光、HUD 進度弧填滿 |
| 2.10–2.80 | 鏡頭 outBack 小幅拉遠後定格；所有軌道歸位 |
| ACTIVE +1.5 s | 輕微殘餘轉動後**停止連續渲染** |

停止＝同一條時間軸以 1.7× 反向播放（任何時刻可中斷、可再啟動，無跳變）；錯誤＝以 1.2× 反向並疊加紅色與相機抖動。

## 6. 狀態機與真實狀態綁定（原型以按鈕模擬服務事件）

圖 3：狀態對照

![狀態對照](obsidian-core-iv/states.jpg)

- `start()` 回傳請求 id；`confirmActive(id)` / `fail(id)` 只接受**目前**的 id，舊回呼一律忽略（測試：stale confirm/fail）。
- 單一時間軸位置＋方向：快速啟停、停止後再啟動、在鎖定階段停止後再啟動（先平滑倒回 hold 再等待確認）都連續無跳變（測試以未中斷播放的最大步長 × 反向倍率為上限，並做過變異測試）。
- PAUSED 只能由 ACTIVE 進入；以覆蓋混合（琥珀色、能量降低、栓/鎖芯退半）表現，不重播時間軸。
- ERROR 由 STARTING/ACTIVE/PAUSED 進入，回到 OFF；色彩不是唯一提示（正式整合時以文字狀態並列，屬階段 C）。
- 動畫四級：極致 / 標準 / 省電（渲染品質與解析度）＋ **無動畫**（每個請求一幀落到最終姿態後停止渲染）。系統動畫縮放 = 0 時自動無動畫；其他縮放值等比改變時間軸速度；網頁版遵守 `prefers-reduced-motion`。
- 穩定（OFF、等待確認除外的穩定 ACTIVE/PAUSED、爆炸切換完成）即停止連續渲染：Android `RENDERMODE_WHEN_DIRTY`，網頁停止 rAF。

## 7. 技術選型

| 選項 | 決定 | 理由 |
| :--- | :--- | :--- |
| GLES 3.0（非 3.1） | 採用 | minSdk 26 全部支援 3.0；不需 compute。3.1 無必要能力 |
| 實體層：SDF raymarch（全螢幕三角形） | 採用 | 程序化厚度、倒角、齒、槽、葉片不需模型或貼圖；可同時算 AO/軟陰影/折射；資產僅 ~21 KB 原始碼 |
| L5：實例化三角帶網格 | 採用 | 緞帶需要真正分離的曲面且數量多；以 `gl_FragDepth` 與實體層共用深度做遮擋；SDF 表達緞帶成本高 |
| 晶體折射 | 採用 | 內部行進 14 步 + 出射後對場景二次行進（不含晶體） |
| HDR 16F + Bloom（半/四分之一解析）+ DoF（12 tap，景深存 alpha）+ ACES | 採用 | 探測 `EXT_color_buffer_half_float/float` 與 FBO 完整性；不支援時退 RGBA8 並關閉 DoF |
| Deferred / path tracing / SSAO 全管線（0mix 式） | 排除 | 行動端成本與體積不成比例；單一前向 raymarch 已取得所需層次 |
| 持續全螢幕背景模糊 | 排除 | #26 禁止 |
| 失敗後備 | 採用 | GLES < 3.0、Shader 編譯/連結失敗、FBO 不完整 → 原生 Canvas 靜態核心並列出原因 |
| Context loss | 採用 | `onSurfaceCreated` 重建所有 program/VAO/FBO；`setPreserveEGLContextOnPause(true)` |

品質分級：省電（56 步、無陰影、無 DoF、0.55 解析）、標準（80 步、18 步陰影、DoF、0.75）、極致（110 步、28 步陰影、DoF、1.0）。原型預設標準；正式預設依實機量測決定。

## 8. 資源與預算

| 項目 | 數值 | 來源 |
| :--- | :--- | :--- |
| Shader + 時間軸資產（原始） | 30,365 B | 本地 `aapt2` 封裝 |
| Shader + 時間軸資產（APK 內壓縮） | 10,915 B | 本地 `aapt2` 封裝（scene.frag 21,164 → 7,155 B） |
| 原型 APK / classes.dex | 見 PR 與 `prototype` workflow 摘要 | CI（本環境無 d8） |
| AdShield 目前 APK | 103,073 B（100.66 KiB） | W5.7 #25 CI |

正式整合的增量估計 = 渲染核心 dex（CoreModel + MiniJson + CoreCamera + CoreRenderer；不含原型 UI/按鈕）＋ 壓縮資產約 10.9 KB。若 dex 增量約 10–15 KB，整合後約 124–129 KB：**超過理想 120,000 B、仍在硬上限 153,600 B 內**；超出理想值的部分會在階段 C 以實測回報，不自行提高上限、不自行降質。

主機（SwiftShader 軟體 GL）的幀時間不代表手機 GPU，故不列為效能證據。

## 9. 自我檢視：已知不足與下一輪方向（待使用者裁決）

1. **密度不及 HaloFlux**：建議方案 A — L7 改為多面板微型 HUD（環內嵌數據格、刻度標籤、波形、計數器，皆為程序化字形條）；方案 B — 鏡頭更近、核心滿版並讓 L1/L7 出框形成前後景裁切；方案 C — L5 光帶數量 10 → 16–24（成本主要在填充率）。
2. L6 虹膜刃在 ACTIVE 時與外殼同色調，爆炸圖中辨識度偏低；可加刃緣倒角高光或刃面刻線。
3. L2 陶瓷板偏暗，主要靠走線與節點辨識；可加板緣倒角高光。
4. 晶體在組裝態正面時接近方形輪廓；可增加切面數或調整預設傾角。
5. 實機項目（幀時間 P50/P95/P99、120 Hz 穩定性、GPU 記憶體、溫度、耗電、Android 8–16 相容）全部 **NOT VERIFIED**。

## 10. 使用者實機測試（POCO F8 Ultra）

- 從 PR 的 `Prototype (OBSIDIAN CORE IV)` workflow 下載 `obsidian-core-prototype-apk`。套件名 `com.waydefu.obsidiancore.proto`，與 AdShield 完全分離、無任何權限。每次 CI 以一次性金鑰簽章：覆蓋安裝較新版本前需先移除舊原型（由裝置擁有者操作；代理不安裝、不卸載、不改設定）。
- 畫面上方顯示：狀態、時間軸位置、RGBA16F/RGBA8、渲染解析度與分級、**幀間隔 P50/P95/P99 與 >8.9 ms 幀數**、CPU 提交時間；穩定後顯示「已穩定：停止連續渲染」。
- 建議操作：啟動 →（等待呼吸）→ 系統確認；暫停/恢復；鎖定途中停止再啟動；錯誤；爆炸剖視；三種畫質與動畫開關；自動示範。
- 原型以 `Surface.setFrameRate(120)` 請求高更新率；是否穩定 120 Hz 以畫面上的幀間隔為準。

## 11. 重現方式

```bash
# 網頁預覽（同一份 Shader/時間軸）：在 prototype/obsidian-core 啟動任一靜態伺服器後開 web/index.html
# 決定性截圖/錄影（Playwright + Chromium）
node prototype/obsidian-core/tools/capture.mjs <outDir> states|start|stop|exploded|poster|stills [w h quality]
# APK（需 Android SDK：platforms;android-34、build-tools）
prototype/obsidian-core/build-prototype.sh
```

測試：`CoreModelTest`（105 項：hold 等待確認、舊回呼、穩定停渲染、中斷連續性、錯誤/暫停、爆炸、緩動端點、壞時間軸拒絕、相機不變量、無動畫級）＋ Java/JS 逐幀一致性（991 幀）。
