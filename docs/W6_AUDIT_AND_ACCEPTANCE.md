# W6 Pre-Release Security Audit & Device Acceptance Report (`2.0.0-rc2` candidate)

Tracking issues: [#3](https://github.com/waydefu/adshield-vpn/issues/3) (Roadmap), [#10](https://github.com/waydefu/adshield-vpn/issues/10) (W6 Gate).

> **Release Gate Verdict: BLOCKED FOR `v2.0.0` GA (`NOT VERIFIED` real-device acceptance gates remain).**  
> W5.5 ([#18](https://github.com/waydefu/adshield-vpn/issues/18)) and the device gates below are prerequisites for GA. The W0–W5 results are historical.

---

## 1. Wave Traceability (W0–W5)

| Wave | Issue | PR | Merge SHA | CI (`build-and-test`) | Signed APK Size | Rule Match P99 |
| :--- | :--- | :--- | :--- | :--- | ---: | ---: |
| W0 | [#4](https://github.com/waydefu/adshield-vpn/issues/4) | [#11](https://github.com/waydefu/adshield-vpn/pull/11) | `9e230e3` | PASS (21s) | 45,779 B (44.71 KiB) | 2.19 µs |
| W1 | [#5](https://github.com/waydefu/adshield-vpn/issues/5) | [#12](https://github.com/waydefu/adshield-vpn/pull/12) | `5f996be` | PASS (25s) | 58,067 B (56.71 KiB) | 2.24 µs |
| W2 | [#6](https://github.com/waydefu/adshield-vpn/issues/6) | [#13](https://github.com/waydefu/adshield-vpn/pull/13) | `4b2c297` | PASS (22s) | 66,259 B (64.71 KiB) | 2.34 µs |
| W3 | [#7](https://github.com/waydefu/adshield-vpn/issues/7) | [#14](https://github.com/waydefu/adshield-vpn/pull/14) | `d4e67b9` | PASS (30s) | 78,547 B (76.71 KiB) | 2.76 µs |
| W4 | [#8](https://github.com/waydefu/adshield-vpn/issues/8) | [#15](https://github.com/waydefu/adshield-vpn/pull/15) | `7e75197` | PASS (20s) | 82,643 B (80.71 KiB) | 2.76 µs |
| W5 | [#9](https://github.com/waydefu/adshield-vpn/issues/9) | [#16](https://github.com/waydefu/adshield-vpn/pull/16) | `4e298be` | PASS (43s) | 90,835 B (88.71 KiB) | 2.50 µs |

## 2. Static Security & Architecture Redline Audit (Single-Agent Self-Review)

The following table records the W5 baseline. The W5.5 host results follow the debt ledger.

*Note: Performed by single main agent following Ponytail Audit / Review methodology — **not** an independent third-party review. Antigravity host-hook auto-activation of Ponytail remains `NOT VERIFIED`.*

| Check | Result | Evidence |
| :--- | :--- | :--- |
| Pure Java / Android Platform SDK (zero 3P runtime deps) | **PASS** | `rg '^import ' src/` contains only `android.*`, `java.*`, `javax.net.ssl.*` |
| No Gradle / Rust / C / C++ / JNI | **PASS** | Zero `.rs`, `.c`, `.cpp`, `.h`, `build.gradle*`, `Cargo.toml` files |
| DNS-only split routing (zero non-DNS capture) | **PASS** | Only `10.111.222.2/32` and `fd00:1:fd00:1:fd00:1:fd00:2/128` routed; zero `0.0.0.0/0` or `::/0` |
| Zero background rule updates / polling | **PASS** | Zero `AlarmManager`, `WorkManager`, `JobScheduler`, `ScheduledExecutorService`, `TimerTask` |
| Strict TLS / zero MITM / zero CA / fail-closed encrypted DNS | **PASS** | Zero `X509TrustManager`/`ALLOW_ALL`/custom `SSLContext`; `PrivacyUpstreamW5Test` verifies untrusted self-signed TLS cert rejection with `0` plaintext UDP fallback |
| Zero tracked secrets / signing keys / APKs | **PASS** | `git ls-files` clean; `.gitignore` blocks `*.keystore`, `*.jks`, `*.apk` |
| Minimal Manifest permissions | **PASS** | Only `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS` |
| Signed APK size budget (`<= 100 KB` / `102,400 B`) | **PASS** | `90,835 bytes` (`88.71 KiB` / `90.84 KB`) |
| Rule matching latency (`P99 <= 1.0 ms`) | **PASS** | `P99 = 2.50 µs` (`0.0025 ms`, `n = 100,000`, 346 rules) |
| All 6 JVM test suites (`DnsPacketTest`, `DnsCoreW4Test`, `BlocklistTest`, `StatsStoreTest`, `StatsChartTest`, `PrivacyUpstreamW5Test`) | **PASS** | Executed locally & on GitHub Actions `ubuntu-latest` |
| Ruleset license & integrity clarity | **PASS** | MIT curated original ruleset (346 rules); manifest SHA-256 explicitly documented as HTTPS manifest integrity check (not independent detached signature) |

### Ponytail Shortcut Debt Ledger (`2 markers, 0 with no trigger`)

1. `src/com/waydefu/adshield/AdShieldVpnService.java:369` — inbound TUN TCP-53 returns `RST+ACK` instead of embedding a userspace TCP stack. Ceiling: UDP-53 inbound + protected TCP-53 upstream fallback. Upgrade trigger: if client Do53-TCP becomes mandatory.
2. `src/com/waydefu/adshield/RuleUpdateManager.java:435` — flat JSON parser for `manifest.json`. Ceiling: flat string/int fields only. Upgrade trigger: if manifest schema introduces nested objects/arrays.

---

### W5.5 source and host evidence

| Change | Evidence |
| :--- | :--- |
| DNS validation, protected transport, RFC 2308 cache and error outcomes | PR #19 (`4e608a3`), `DnsSecurityCacheW55Test` |
| Rule/network epochs, scope, TUN cleanup and IPv6 parsing | PR #20 (`de9e46b`), `DnsRaceCompatW55Test` |
| 256 KiB retained history, off-lock writes, clear-epoch protection and backup exclusions | PR #21 (`fec0e47`), `StatsStoreTest`, manifest backup rules |
| Proportional charts, user data compatibility, signed APK identity | [PR #22](https://github.com/waydefu/adshield-vpn/pull/22), `StatsChartTest`, `LegacyPreferencesTest`, two verified builds with the same signing certificate and CI version comparison |

The local checks use Ponytail Full manually and a single-agent self-review. AGY hook activation and release execution with repository signing secrets remain `NOT VERIFIED`.


## 3. Blocking Real-Device Acceptance Gates (`NOT VERIFIED`)

The following Issue #10 acceptance items **cannot** be marked PASS without live device execution on POCO F8 Ultra (`25102PCBEG`, Android 16 / API 36) and multi-API testing:

| Gate | Target | Status | Blocker / How to Verify |
| :--- | :--- | :--- | :--- |
| Install `2.0.0-rc2` APK on F8 Ultra | Clean install & start | **NOT VERIFIED** | Workstation `f8-redline` hook prohibits agent-run `adb install`; user installs manually via ADB port 5038 |
| Same-signature in-place upgrade | Preserve rule lists and app scope on update | **NOT VERIFIED** | JVM fixture reads `v1.0.2` preference values. Confirm on device using a lower-code APK signed with the same key. |
| F8 Ultra PSS memory | `<= 25 MB` | **NOT VERIFIED** | `adb -P 5038 -s <SERIAL> shell dumpsys meminfo com.waydefu.adshield \| grep "TOTAL PSS"` |
| F8 Ultra idle avg CPU | `<= 0.1%` | **NOT VERIFIED** | Sample `/proc/$(pidof com.waydefu.adshield)/stat` over 300s screen-off idle window |
| F8 Ultra 24h paired idle battery | `<= 0.5 pp` extra drain | **NOT VERIFIED** | Requires paired 24h ON vs OFF run recording battery uncertainty |
| F8 Ultra 72h continuous stability | `>= 72h` no crash/drop | **NOT VERIFIED** | Requires 72h wall-clock run checking `dumpsys activity services` & `tun0` |
| Real-world app matrix | HyperOS, Chrome, LINE, Dcard, 巴哈, 番茄小說, 鳴潮/原神/崩鐵/終末地 | **NOT VERIFIED** | Requires interactive ON/OFF testing for leaks, false positives, login/download/latency |
| Functional device checks | Wi-Fi↔Cellular switch, manual rule update/rollback, DoT/DoH live query, Canvas stats render & rotation | **NOT VERIFIED** | Verify interactively on F8 Ultra after installing `2.0.0-rc2` |
| Android 8–16 compatibility matrix | API 26–36 | **NOT VERIFIED** | Only F8 Ultra (API 36) physically available locally |
