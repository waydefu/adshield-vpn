# AdShield Baselines, Benchmarks & Device Test Matrix

## 1. Measurement Definitions

| Metric | Unit & Tool | Exact Command / Method |
| :--- | :--- | :--- |
| Signed APK size | Exact bytes + KiB (`1024 B`) & KB (`1000 B`) | `stat -c%s build/adshield-release.apk` after `./build.sh` (zipaligned + v2/v3 signed) |
| Rule match latency | Microseconds (`us`) P50 / P95 / P99 | `java -cp build/test_classes:build/classes RuleMatchBenchmark res/raw/blocklist.txt` (20k warmup + 100k mixed lookups) |
| Memory (PSS) | MB (`TOTAL PSS` KiB ÷ 1024) | `adb -s <SERIAL> shell dumpsys meminfo com.waydefu.adshield \| grep "TOTAL PSS"` |
| Idle avg CPU | `%` of **1 CPU core** (`delta_ticks / (clk_tck * wall_s) * 100`) and `%` of **total 8-core capacity** (÷ 8), both reported | Sample `/proc/<pid>/stat` fields 14+15 (`utime+stime`) at `t=0` and `t=300s` with screen off |
| 24h extra idle battery | Percentage points (`pp`) | Paired 24h idle drain on POCO F8 Ultra (VPN ON vs VPN OFF, same Wi-Fi/airplane/radio conditions, repeated & uncertainty recorded) |
| 72h stability | Hours without crash/ANR/TUN drop | Check `dumpsys activity services com.waydefu.adshield` `createTime`, `tun0` presence, and zero `AndroidRuntime` crashes |

## 2. Recorded Baselines

### v1.0.2 Baseline (Commit `a448605`, 2026-12-04)

| Metric | Value | Environment / Status |
| :--- | :--- | :--- |
| Signed APK size | **45,779 bytes** (`44.71 KiB` / `45.78 KB`) | ARM64 Ubuntu PRoot, OpenJDK 21, `android-34`, `d8 36.0.0` — **PASS** (`<= 100 KiB`) |
| Rule count | **289** unique domains | `res/raw/blocklist.txt` |
| Rule match P50 / P95 / P99 | `NOT RUN` on exact `a448605` (harness added in W0; see W0 row below on identical matcher) | — |
| F8 Ultra PSS / Idle CPU / 24h Battery / 72h Stability | **NOT VERIFIED** (APK installed on F8 Ultra `25102PCBEG` Android 16 API 36, VPN inactive during W0 baseline capture) | Deferred to live device verification / W6 |

### W0 Verification Snapshot (2026-12-04, `w0/governance-stats-benchmarks`)

| Metric | Value | Status |
| :--- | :--- | :--- |
| Signed APK size | **45,779 bytes** (`44.71 KiB` / `45.78 KB`) | **PASS** (`+0 bytes` vs v1.0.2) |
| Rule match latency (`n=100,000`, 289 rules) | **P50 = 0.26 µs**, **P95 = 0.78 µs**, **P99 = 2.50 µs** (`0.0025 ms`), max = 179.48 µs | **PASS** (`<= 1.0 ms`) |
| Unit tests | `DnsPacketTest`, `BlocklistTest` (289 rules), `StatsStoreTest` (incl. 6-thread concurrency) | **PASS** |
| F8 Ultra live PSS / Idle CPU / 24h / 72h | **NOT VERIFIED** (requires user `adb install` of W0 build + active VPN measurement) | **NOT VERIFIED** |

### W1 Verification Snapshot (2026-12-04, `w1/rules-metadata-manual-update`)

| Metric | Value | Status |
| :--- | :--- | :--- |
| Signed APK size | **58,067 bytes** (`56.71 KiB` / `58.07 KB`) | **PASS** (`+12,288 bytes` vs W0, `<= 100 KiB`) |
| Rule count | **346** curated structured rules (`ad: 209`, `tracker: 43`, `analytics: 69`, `system_ad: 25`, 0 redundant) | **PASS** |
| Rule match latency (`n=100,000`, 346 rules) | **P50 = 0.31 µs**, **P95 = 0.68 µs**, **P99 = 2.14 µs** (`0.0021 ms`) | **PASS** (`<= 1.0 ms`) |
| Unit tests | `DnsPacketTest`, `BlocklistTest` (346 rules + W1 update/rollback/corruption), `StatsStoreTest` | **PASS** |
| F8 Ultra live update / PSS | **NOT VERIFIED** (pending device install) | **NOT VERIFIED** |

### W2 Verification Snapshot (2026-12-04, `w2/stats-core-history`)

| Metric | Value | Status |
| :--- | :--- | :--- |
| Signed APK size | **66,259 bytes** (`64.71 KiB` / `66.26 KB`) | **PASS** (`+8,192 bytes` vs W1, `<= 100 KiB`) |
| Rule match latency (`n=100,000`, 346 rules) | **P50 = 0.21 µs**, **P95 = 1.09 µs**, **P99 = 2.60 µs** (`0.0026 ms`) | **PASS** (`<= 1.0 ms`) |
| Unit tests | `DnsPacketTest`, `BlocklistTest`, `StatsStoreTest` (reconciliation, 30d retention, Other overflow, atomic reload, corruption, rule-swap immutability, concurrency) | **PASS** |
| F8 Ultra live persistence / PSS | **NOT VERIFIED** (pending device install) | **NOT VERIFIED** |

### W3 Verification Snapshot (2026-12-04, `w3/native-stats-ui`)

| Metric | Value | Status |
| :--- | :--- | :--- |
| Signed APK size | **78,547 bytes** (`76.71 KiB` / `78.55 KB`) | **PASS** (`+12,288 bytes` vs W2, `<= 100 KiB`) |
| Rule match latency (`n=100,000`, 346 rules) | **P50 = 0.26 µs**, **P95 = 0.68 µs**, **P99 = 1.98 µs** (`0.0020 ms`) | **PASS** (`<= 1.0 ms`) |
| Unit tests | `DnsPacketTest`, `BlocklistTest`, `StatsStoreTest`, `StatsChartTest` (empty/single/tiny-slice/Other/a11y) | **PASS** |
| F8 Ultra live UI render / rotation / PSS | **NOT VERIFIED** (pending device install) | **NOT VERIFIED** |

### W4 Verification Snapshot (2026-12-04, `w4/dns-core-hardening`)

| Metric | Value | Status |
| :--- | :--- | :--- |
| Signed APK size | **82,643 bytes** (`80.71 KiB` / `82.64 KB`) | **PASS** (`+4,096 bytes` vs W3, `<= 100 KiB`) |
| Rule match latency (`n=100,000`, 346 rules) | **P50 = 0.21 µs**, **P95 = 1.09 µs**, **P99 = 2.76 µs** (`0.0028 ms`) | **PASS** (`<= 1.0 ms`) |
| Unit & fuzz tests | `DnsPacketTest`, `DnsCoreW4Test` (TTL/OPT/neg-cache/LRU/CNAME/pointer-loop/TCP-RST), `BlocklistTest`, `StatsStoreTest`, `StatsChartTest` | **PASS** |
| F8 Ultra live cache/CNAME/network-switch | **NOT VERIFIED** (pending device install) | **NOT VERIFIED** |

### W5 Verification Snapshot (2026-12-04, `w5/privacy-encrypted-dns-ux`)

| Metric | Value | Status |
| :--- | :--- | :--- |
| Signed APK size | **90,835 bytes** (`88.71 KiB` / `90.84 KB`) | **PASS** (`+8,192 bytes` vs W4, `<= 100 KiB`) |
| Rule match latency (`n=100,000`, 346 rules) | **P50 = 0.42 µs**, **P95 = 0.83 µs**, **P99 = 2.71 µs** (`0.0027 ms`) | **PASS** (`<= 1.0 ms`) |
| Unit & TLS negative tests | All 6 suites (`DnsPacketTest`, `DnsCoreW4Test`, `BlocklistTest`, `StatsStoreTest`, `StatsChartTest`, `PrivacyUpstreamW5Test` incl. untrusted self-signed TLS rejection + zero plaintext fallback) | **PASS** |
| F8 Ultra live DoT/DoH / battery delta | **NOT VERIFIED** (pending device install) | **NOT VERIFIED** |

### W5.5 Local Verification (2026-12-04, `2.0.0-rc2` candidate)

| Metric | PR #21 baseline (`fec0e47`) | RC2 candidate |
| :--- | ---: | ---: |
| Signed APK | 98,977 bytes (98.98 KB / 96.66 KiB) | 98,977 bytes (98.98 KB / 96.66 KiB) |
| Rule match P99 (`n=100,000`, 346 rules) | 2.71 µs | 1.09 µs |
| JVM suites | 8 PASS | 9 PASS, including legacy preference loading |

Both builds used ARM64 Ubuntu PRoot, OpenJDK 21, and Android platform 34. The APK meets the 100 KB project target and the 102,400-byte CI limit. The P99 target is 1,000 µs. The individual timing samples vary with host scheduling. F8 Ultra memory, idle CPU, battery, and stability remain `NOT VERIFIED`.


### W5.6 Host Regression (`2.0.0-rc3` candidate)

| Metric | RC2 baseline (`da14113`) | RC3 host candidate |
| :--- | ---: | ---: |
| Signed APK | 98,977 bytes (98.98 KB / 96.66 KiB) | 98,977 bytes (98.98 KB / 96.66 KiB) |
| Rule match P99 (`n=100,000`, 346 rules) | 2.03 µs | 0.78 µs |

ARM64 Ubuntu PRoot, OpenJDK 21, API 34, d8 36.0.0. Both samples meet the 1 ms target. An alternating RC2/RC3/RC2/RC3 run with the same 346 rules recorded P99 values of 1.98/1.88/1.88/1.72 µs. Individual latency samples include host scheduling noise. The project and CI size limits remain 100,000 bytes and 102,400 bytes, respectively. Final merged-source measurements are linked from [#23](https://github.com/waydefu/adshield-vpn/issues/23).

### W5.7 Host Regression (`2.0.0-rc4` candidate, #25)

| Metric | RC3 baseline (`51227b6`) | RC4 (PR #27 CI) |
| :--- | ---: | ---: |
| Signed APK | 98,977 bytes (98.98 KB / 96.66 KiB) | 103,073 bytes (103.07 KB / 100.66 KiB), `+4,096 bytes` |
| Size budget | `<= 102,400 bytes` (W0–W5.6) | Ideal `<= 120,000 bytes`: **PASS**; hard `<= 153,600 bytes`: **PASS** |
| Rule match P99 (`n=100,000`, 346 rules) | 1.56 µs | 3.16 µs / 2.21 µs (two CI builds) |
| JVM suites | 9 PASS | 9 PASS; `ReleaseGateTest.py` 10 tests |

CI ran on GitHub `ubuntu-latest` with JDK 21, platform 34 and the runner's build-tools. The growth comes from the new counters, history line, delivery classification and UI text; d8 output and zip alignment round the APK in 4 KiB steps. RC4 exceeds the earlier 102,400-byte limit, which W5.7 replaced. A local sample on the same source (x86-64 container, OpenJDK 21, Robolectric `android-all` API 34 classpath, no d8) recorded P99 1.49 µs. All samples meet the 1 ms target and include host scheduling noise. Device PSS, CPU, battery and stability remain `NOT VERIFIED`.

#### DoH and DoT

Run `java -cp build/test_classes:build/classes DnsSecurityCacheW55Test` after `./build.sh`. The harness uses a local TLS peer, the same 24 synthetic queries and response TTLs, a fresh cache/connection per mode and an immediate repeat of the identical corpus for warm cache. A TLS handshake counter increments on completed server handshakes. P50/P95/P99 are elapsed client resolver/cache times. This is a loopback sample with JVM TLS and TCP behavior. The same harness on RC2 produced cold DoT/DoH P99 of 42.703/51.972 ms with the same handshake counts. A single loopback sample cannot establish a device latency or power regression.

| Mode | Cache | TLS handshakes | P50 / P95 / P99 (ms) |
| :--- | :--- | ---: | ---: |
| DoT | Cold | 1 | 40.024 / 41.566 / 43.921 |
| DoH | Cold | 24 | 12.589 / 51.863 / 52.505 |
| DoT | Warm | 0 | 0.004 / 0.005 / 0.013 |
| DoH | Warm | 0 | 0.004 / 0.006 / 0.007 |

For the F8 Ultra comparison, use the same provider, fixed controlled query corpus, route and network conditions for both modes. Alternate DoT and DoH run order. Start each cold run with fresh app DNS cache and transport state and immediately repeat the corpus for warm cache. Capture elapsed query time and handshake counts using a controlled upstream or endpoint instrumentation where available. Record sample size, P50/P95/P99, lookup failures, median and peak PSS, and app CPU deltas for the same intervals. Pair repeated 24-hour idle runs under the same conditions, with VPN-off controls and battery uncertainty as above. Report unavailable observations as `NOT VERIFIED`. Device latency, CPU, PSS, and power for both modes remain `NOT VERIFIED`. Revisit HTTP connection reuse if paired device results exceed the resource budget and a secure bounded implementation fits the APK target.

## 3. W0 Rule Inventory (Handoff to W1 #5)

Existing `res/raw/blocklist.txt` contains **289** unique valid domains across 6 sections:

| Section | Count | Planned Primary Category (W1) |
| :--- | ---: | :--- |
| Google AdMob / DoubleClick / GAM / AdSense / Firebase Telemetry | 26 | `ad` / `analytics` |
| Mobile Ad Networks & Mediation | 60 | `ad` |
| Major Web Ad Exchanges & Popups | 93 | `ad` / `tracker` |
| Taiwan / Japan / Korea / Asia Ad Networks | 55 | `ad` |
| Attribution, Analytics & Telemetry Trackers | 37 | `tracker` / `analytics` |
| Xiaomi / HyperOS System Ads | 18 | `system_ad` |

**15 redundant subdomain rules** (already covered by a parent domain suffix in the same file, queued for cleanup in W1 rather than modifying rules in W0):
`ssl.google-analytics.com`, `www.google-analytics.com`, `adx.ads.heytapmobi.com`, `px.ads.linkedin.com`, `ad.bridgewell.com`, `bc.ad.daum.net`, `display.ad.daum.net`, `rum.browser-intake-datadoghq.com`, `logs.browser-intake-datadoghq.com`, `incoming.telemetry.mozilla.org`, `api.ad.xiaomi.com`, `sdkconfig.ad.xiaomi.com`, `sdkconfig.ad.intl.xiaomi.com`, `globalapi.ad.xiaomi.com`, `new.api.ad.xiaomi.com`.

## 4. Android 8–16 Compatibility Test Matrix

| API Level | Android Version | Key Behaviors to Verify | Status |
| :--- | :--- | :--- | :--- |
| API 26–28 | Android 8.0–9 | `startForegroundService`, notification channel, `VpnService.Builder` | NOT VERIFIED |
| API 29–30 | Android 10–11 | `Tile.setSubtitle`, Private DNS detection, scoped packages | NOT VERIFIED |
| API 31–33 | Android 12–13 | FGS launch restrictions, `POST_NOTIFICATIONS` runtime permission | NOT VERIFIED |
| API 34 | Android 14 | `FOREGROUND_SERVICE_SPECIAL_USE`, `PendingIntent` QS tile collapse | NOT VERIFIED |
| API 35–36 | Android 15–16 | Edge-to-edge insets (`fitsSystemWindows`), F8 Ultra HyperOS background keep-alive | Partial (v1.0.0 DNS test PASS; W0+ NOT VERIFIED) |

## 5. Device Evidence Storage

F8 Ultra real-device logs and paired measurements will be stored under `docs/evidence/` (never committing private user DNS histories, tokens, or pairing codes).

### Memory target (2026-12-22)

The owner changed the memory target from `<= 25 MB` to `<= 70 MB` in the background with no sustained growth over 72 hours. The earlier target had not been checked on a device. F8 Ultra, Android 17, `TOTAL PSS` in KiB, swap included:

| Build and state | Readings |
| :--- | :--- |
| `2.0.0-rc12` source, test key, protection off, background | 33,094 / 29,959 |
| `2.0.0-rc13` source, test key, protection off, background | 35,768 / 36,728 |
| `2.0.0-rc13` release APK, protection on, background, about 35 minutes after start | 58,350 / 60,959 |

- `2.0.0-rc12`, which has no 3D core, is already above 25 MB, so the 3D core is not the main cause. It adds about 5 MB in the background.
- About 35,000 KiB of the 60,959 KiB reading is swap. Why the release app reads higher than the side-by-side builds is not yet known; protection, uptime and swap all differ.
- These readings set the target. They are not an acceptance result.

### rc13 after 158 hours, and the log-row fix (2026-12-29)

`2.0.0-rc13` release APK, F8 Ultra, protection on since 2026-12-22 22:54, same process throughout, in the background:

| State | Native `Heap Alloc` (KiB) | `TOTAL PSS` (KiB) |
| :--- | :--- | :--- |
| Settlement reading, five in a row | 44,453–44,467 | 76,635–81,378 |
| Activity recreated, analysis tab not opened | 30,267–30,270 | 62,387–63,591 |

- rc13 fails the 70 MB target. The analysis tab builds up to 150 log rows, and they stayed in memory after the user left the tab or the app. The amount is bounded, so this is not an unbounded leak.
- Ruled out by measurement: 10 rebuilds of the 3D core, and 120 DoT reconnects plus 200 queries in a separate process.

The fix keeps log rows only while their tab is on screen. Same phone, one test app that can run either behaviour, 150 synthetic entries, protection off. Each value is the lowest of seven readings:

| State | Before: `Heap Alloc` / PSS | After: `Heap Alloc` / PSS |
| :--- | :--- | :--- |
| Home only | 22,388 / 46,428 | 18,549 / 43,708 |
| After opening the analysis tab | 37,410 / 65,857 | 22,051 / 51,547 |
| Then back to the home tab | 37,421 / 69,398 | 22,061 / 52,368 |

- Read several times and take the lowest: the first reading after leaving the app includes up to 16 MB that has not been collected yet.
- This is not an acceptance result. The release candidate with the fix still needs its own 72-hour run.
