# W6 Pre-Release Security Audit & Device Acceptance Report (latest candidate `2.0.0-rc11`)

Tracking issues: [#3](https://github.com/waydefu/adshield-vpn/issues/3) (Roadmap), [#10](https://github.com/waydefu/adshield-vpn/issues/10) (W6 Gate).

> **Release Gate Verdict: BLOCKED FOR `v2.0.0` GA (`NOT VERIFIED` real-device acceptance gates remain).**  
> W5.5 ([#18](https://github.com/waydefu/adshield-vpn/issues/18)), W5.6 ([#23](https://github.com/waydefu/adshield-vpn/issues/23)), W5.7 ([#25](https://github.com/waydefu/adshield-vpn/issues/25)) and the device gates below are prerequisites for GA.  
> **Scope (owner decision, 2026-12-12, [#10 record](https://github.com/waydefu/adshield-vpn/issues/10#issuecomment-7648042320)):** v2.0.0 was to ship the static home core (`CoreStaticView`) with W5.8 ([#26](https://github.com/waydefu/adshield-vpn/issues/26), 3D core) deferred. **Changed 2026-12-22:** the owner put the 3D core into v2.0.0. PR [#50](https://github.com/waydefu/adshield-vpn/pull/50) integrates it, `2.0.0-rc13` is the first candidate with it, and the 3D row below applies.  
> Sections 1 and 2 are historical results for `2.0.0-rc4` and earlier. Section 3 tracks the latest candidate. A device result counts for GA only when measured on the final candidate.

---

## 1. Wave Traceability (W0–W5, historical)

| Wave | Issue | PR | Merge SHA | CI (`build-and-test`) | Signed APK Size | Rule Match P99 |
| :--- | :--- | :--- | :--- | :--- | ---: | ---: |
| W0 | [#4](https://github.com/waydefu/adshield-vpn/issues/4) | [#11](https://github.com/waydefu/adshield-vpn/pull/11) | `9e230e3` | PASS (21s) | 45,779 B (44.71 KiB) | 2.19 µs |
| W1 | [#5](https://github.com/waydefu/adshield-vpn/issues/5) | [#12](https://github.com/waydefu/adshield-vpn/pull/12) | `5f996be` | PASS (25s) | 58,067 B (56.71 KiB) | 2.24 µs |
| W2 | [#6](https://github.com/waydefu/adshield-vpn/issues/6) | [#13](https://github.com/waydefu/adshield-vpn/pull/13) | `4b2c297` | PASS (22s) | 66,259 B (64.71 KiB) | 2.34 µs |
| W3 | [#7](https://github.com/waydefu/adshield-vpn/issues/7) | [#14](https://github.com/waydefu/adshield-vpn/pull/14) | `d4e67b9` | PASS (30s) | 78,547 B (76.71 KiB) | 2.76 µs |
| W4 | [#8](https://github.com/waydefu/adshield-vpn/issues/8) | [#15](https://github.com/waydefu/adshield-vpn/pull/15) | `7e75197` | PASS (20s) | 82,643 B (80.71 KiB) | 2.76 µs |
| W5 | [#9](https://github.com/waydefu/adshield-vpn/issues/9) | [#16](https://github.com/waydefu/adshield-vpn/pull/16) | `4e298be` | PASS (43s) | 90,835 B (88.71 KiB) | 2.50 µs |

## 2. Static Security & Architecture Redline Audit (Self-Review, historical: W5 baseline to `2.0.0-rc4`)

The following table records the W5 baseline. The W5.5 and W5.6 host results follow the debt ledger.

*Note: maintainer self-review — **not** an independent third-party review.*

| Check | Result | Evidence |
| :--- | :--- | :--- |
| Pure Java / Android Platform SDK (zero 3P runtime deps) | **PASS** | `rg '^import ' src/` contains only `android.*`, `java.*`, `javax.net.ssl.*` |
| No Gradle / Rust / C / C++ / JNI | **PASS** | Zero `.rs`, `.c`, `.cpp`, `.h`, `build.gradle*`, `Cargo.toml` files |
| DNS-only split routing (zero non-DNS capture) | **PASS** | Only `10.111.222.2/32` and `fd00:1:fd00:1:fd00:1:fd00:2/128` routed; zero `0.0.0.0/0` or `::/0` |
| Zero background rule updates / polling | **PASS** | Zero `AlarmManager`, `WorkManager`, `JobScheduler`, `ScheduledExecutorService`, `TimerTask` |
| Strict TLS / zero MITM / zero CA / fail-closed encrypted DNS | **PASS** | Zero `X509TrustManager`/`ALLOW_ALL`/custom `SSLContext`; `PrivacyUpstreamW5Test` verifies untrusted self-signed TLS cert rejection with `0` plaintext UDP fallback |
| Zero tracked secrets / signing keys / APKs | **PASS** | `git ls-files` clean; `.gitignore` blocks `*.keystore`, `*.jks`, `*.apk` |
| Minimal Manifest permissions | **PASS** | Only `INTERNET`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS` |
| Signed APK size budget at W5 (`<= 100 KB` / `102,400 B`; superseded in W5.7 by ideal `120,000 B` / hard `153,600 B`) | **PASS** | `90,835 bytes` (`88.71 KiB` / `90.84 KB`) |
| Rule matching latency (`P99 <= 1.0 ms`) | **PASS** | `P99 = 2.50 µs` (`0.0025 ms`, `n = 100,000`, 346 rules) |
| All 6 JVM test suites (`DnsPacketTest`, `DnsCoreW4Test`, `BlocklistTest`, `StatsStoreTest`, `StatsChartTest`, `PrivacyUpstreamW5Test`) | **PASS** | Executed locally & on GitHub Actions `ubuntu-latest` |
| Ruleset license & integrity clarity | **PASS** | MIT curated original ruleset (346 rules); manifest SHA-256 explicitly documented as HTTPS manifest integrity check (not independent detached signature) |

### Shortcut Debt Ledger (`3 markers, 0 with no trigger`)

1. `src/com/waydefu/adshield/AdShieldVpnService.runTunReadLoop` — inbound TUN TCP-53 returns `RST+ACK` instead of embedding a userspace TCP stack. Ceiling: UDP-53 inbound + protected TCP-53 upstream fallback. Upgrade trigger: if client Do53-TCP becomes mandatory.
2. `src/com/waydefu/adshield/RuleUpdateManager.java` — flat JSON parser for `manifest.json`. Ceiling: flat string/int fields only. Upgrade trigger: if manifest schema introduces nested objects/arrays.

3. `UpstreamDnsResolver.queryDoh` keeps one HTTP/1.1 TLS connection per cache miss. Revisit after paired device measurements breach the resource budget and a bounded implementation fits the APK target.

---

### W5.5 source and host evidence

| Change | Evidence |
| :--- | :--- |
| DNS validation, protected transport, RFC 2308 cache and error outcomes | PR #19 (`4e608a3`), `DnsSecurityCacheW55Test` |
| Rule/network epochs, scope, TUN cleanup and IPv6 parsing | PR #20 (`de9e46b`), `DnsRaceCompatW55Test` |
| 256 KiB retained history, off-lock writes, clear-epoch protection and backup exclusions | PR #21 (`fec0e47`), `StatsStoreTest`, manifest backup rules |
| Proportional charts, user data compatibility, signed APK identity | [PR #22](https://github.com/waydefu/adshield-vpn/pull/22), `StatsChartTest`, `LegacyPreferencesTest`, two verified builds with the same signing certificate and CI version comparison |

The local checks are a maintainer self-review. Release execution with repository signing secrets remains `NOT VERIFIED`.


### W5.6 host acceptance

| Finding | Baseline | RC3 evidence |
| :--- | :--- | :--- |
| DoT cancel during blocked I/O | Cancellation waited for the framing lock held by a blocked caller. | TLS handshake and response-read loopback cancellation, queued request rejection, protected framing and fresh-generation reuse. |
| History commits and clear | Disk regressed to the earlier snapshot with dirty false. A delayed clear deleted newly persisted data. | Coordinated writers reload the latest history. Clear returns while disk is held, preserves post-clear data, and retries a failed disk clear. |
| Session side effects | Source wrote global state on the reader before checking ownership. | Callback queue tests deliver old failure/revoke events after restart and scope replacement. Actual Android revoke ordering remains a device check. |
| DoH transport cost | One TLS connection per cache miss in source. | Loopback handshake and latency comparison in [BENCHMARKS.md](BENCHMARKS.md). Device resource cost remains `NOT VERIFIED`. |
| GA release gate | Release workflow checked keys without W5.6/W6 acceptance. | `ReleaseGateTest.py` covers accepted and rejected fixtures, including issue state, evidence, source, CI, certificate, size and payload. |

RC3 candidate notes cover cancelable DoT, ordered history persistence, session isolation, and GA release checks. App routing and runtime dependencies continue to follow [ARCHITECTURE.md](ARCHITECTURE.md). The 346 built-in rules are project-maintained under the repository MIT license. Manual HTTPS rule checks continue to validate integrity against the manifest digest. [Privacy and reporting](../SECURITY.md).

### W5.7 host acceptance

| Change | Evidence |
| :--- | :--- |
| Rule block execution rate: raw attempts and TUN writes, cancellation excluded, history `X` line, `—` without samples | [PR #27](https://github.com/waydefu/adshield-vpn/pull/27), `StatsStoreTest` (coordinator decisions, failures, cancel, pause, whitelist, CNAME, 8×2,000 concurrent deliveries, legacy and malformed history, write failure, clear), [STATS_MODEL.md §8](STATS_MODEL.md#8-rule-block-execution-rate-w57) |
| APK budget: ideal 120,000 B, hard 160,000 B (153,600 B until the 3D core, #26) in CI, release and GA gate; #25 required for GA | `ReleaseGateTest.py` (120,000/120,001/160,000/160,001 B, on-disk APK at 160,000/160,001 B, open #25) |
| `2.0.0-rc4` signed APK | 103,073 bytes, `+4,096` vs RC3; see [BENCHMARKS.md](BENCHMARKS.md) |

Maintainer self-review; not an independent review.

## 3. Blocking Real-Device Acceptance Gates (`NOT VERIFIED`)

### Latest candidate: `2.0.0-rc11`

| Item | Value |
| :--- | :--- |
| Source | `main` `fa5faed540d30865376c056ed023f3b81d293341` (PR #36), `versionCode=14` |
| Signed APK | 136,520 bytes (16,520 B over the 120,000 B ideal, 17,080 B under the 153,600 B hard limit), SHA-256 `02d420a6b2415dcc15898efcb5722eee2b68ce4a8f05781aa72bc2054c623d23` |
| Signer | `signedMode=release`, certificate SHA-256 `f54add41f16722600fba5d053df46f74d232d48b820b032459dd78ee99a3e2e0` |
| Record | [#10 rc11 record](https://github.com/waydefu/adshield-vpn/issues/10#issuecomment-7455831032) |

Results from `2.0.0-rc5` to `2.0.0-rc10` are listed in the #10 comments. They are history and do not count as GA evidence for a later candidate.

The following Issue #10 acceptance items **cannot** be marked PASS without live device execution on POCO F8 Ultra (`25102PCBEG`, Android 16 / API 36) and multi-API testing:

| Gate | Target | Status | Blocker / How to Verify |
| :--- | :--- | :--- | :--- |
| Install candidate APK on F8 Ultra | Install & start | **PASS** (`2.0.0-rc11`, release key, upgrade over `2.0.0-rc10`) | [#10 record](https://github.com/waydefu/adshield-vpn/issues/10#issuecomment-7455831032): installed `base.apk` SHA-256 matches the release asset, cold start `Status: ok`, no crash-buffer entries |
| Second-device clean install | Install & start on a device with no earlier version | **NOT VERIFIED** | Sideload test in progress per the #10 rc10 and rc11 records. |
| Same-signature in-place upgrade | Preserve rule lists and app scope on update | **NOT VERIFIED** | Install-level upgrades with the release key passed from `2.0.0-rc6` through `2.0.0-rc11`. Rule lists, app scope and stats history after the upgrade were not compared item by item. |
| Static home core (fallback since `2.0.0-rc13`) | `CoreStaticView` OFF / ACTIVE / PAUSED render | **PASS** (historical: `2.0.0-rc5`, `2.0.0-rc8`) | Owner visual confirmation in the #10 records: OFF, ACTIVE and PAUSED on [rc5](https://github.com/waydefu/adshield-vpn/issues/10#issuecomment-7453747713), ACTIVE and PAUSED again on [rc8](https://github.com/waydefu/adshield-vpn/issues/10#issuecomment-7454601478). From `2.0.0-rc13` it is the fallback for the 3D core and scales with the layout, so these results do not cover its new size. Confirm again on the final candidate. |
| 3D core (W5.8, #26) | Start/stop, lifecycle, GL resources, fallback matrix, power and heat | **NOT VERIFIED** on a release candidate | Applies from `2.0.0-rc13`. |
| `2.0.0-rc11` visual checks | Donut legend layout, usage notice, insight card, toast second line | **NOT VERIFIED** | Needs owner screenshots. The device rejects injected input over adb. |
| F8 Ultra PSS memory | `<= 70 MB` in the background, no sustained growth over 72h | **NOT VERIFIED** | `2.0.0-rc13` failed: 76,635–81,378 KiB in the background after 158 hours, because log rows stayed in memory ([record](BENCHMARKS.md#rc13-after-158-hours-and-the-log-row-fix-2026-12-29)). `2.0.0-rc14` carries the fix and needs its own run, with the analysis tab opened during it. `adb -s <SERIAL> shell dumpsys meminfo com.waydefu.adshield`: read `TOTAL PSS` and the `Native Heap` `Heap Alloc` column at the start and end of the 72h run. Target changed from `<= 25 MB` by the owner on 2026-12-22; see the [measurements](BENCHMARKS.md#memory-target-2026-12-22). |
| F8 Ultra idle avg CPU | `<= 0.1%` | **NOT VERIFIED** | Sample `/proc/$(pidof com.waydefu.adshield)/stat` over 300s screen-off idle window |
| F8 Ultra 24h paired idle battery | `<= 0.5 pp` extra drain | **NOT VERIFIED** | Requires paired 24h ON vs OFF run recording battery uncertainty |
| F8 Ultra 72h continuous stability | `>= 72h` no crash/drop | **NOT VERIFIED** | `2.0.0-rc13` ran 158 hours (2026-12-22 22:54 to 2026-12-29 12:58) in one process and one VPN session with no new exit record; that does not count for a later candidate. Requires 72h wall-clock run checking `dumpsys activity services` & `tun0` |
| Real-world app matrix | HyperOS, Chrome, LINE, Dcard, 巴哈, 番茄小說, 鳴潮/原神/崩鐵/終末地 | **NOT VERIFIED** | Requires interactive ON/OFF testing for leaks, false positives, login/download/latency |
| Functional device checks | Wi-Fi↔Cellular switch, manual rule update/rollback, DoT/DoH live query, Canvas stats render & rotation | **NOT VERIFIED** | Verify interactively on F8 Ultra after installing the candidate |
| Live cancellation and stats lifecycle | Stop/restart, permission revoke, scope/rule changes on a stalled DoT upstream, clear/flush under DNS load | **NOT VERIFIED** | Check UI responsiveness, process restart and ANR logs. |
| Rule block execution rate | Writes, attempts and failures match TUN outcomes in today/7d/30d views; label never reads as an ad blocking rate | **NOT VERIFIED** | Compare the home and stats lines after mixed blocked/allowed traffic, a stop during traffic, and a clear. |
| DoH vs DoT | Same corpus and network under cold/warm cache, plus CPU/PSS and paired battery | **NOT VERIFIED** | Use the [benchmark procedure](BENCHMARKS.md#doh-and-dot). |
| Android 8–16 compatibility matrix | API 26–36 | **NOT VERIFIED** | Only F8 Ultra (API 36) physically available locally |

## 4. GA Acceptance Record

The current release workflow handles GA tag pushes and manual dispatch with the same check. Close #18, #23, #25 and #10 with the `completed` reason only after their acceptance. The gate does not read #26, so the 3D rows above need a manual check. The repository owner records the latest decision as a comment on #10. The first line is `adshield-ga-acceptance-v1` and the remainder is JSON. An explicit `FAIL` decision supersedes an earlier `PASS`. The device report is another #10 issue comment and includes the full tested candidate commit, APK SHA-256, and signing certificate SHA-256. The gate rejects a candidate or GA APK above 160,000 bytes. Publish only from refs that contain the W5.7 workflow. Older refs carry their historical workflow definitions.

```json
{
  "status": "PASS",
  "engineering": {"18": "<W5.5 merge SHA>", "23": "<W5.6 merge SHA>", "25": "<W5.7 merge SHA>"},
  "candidate": {
    "commit": "<tested RC SHA>", "apkSha256": "<tested RC APK SHA-256>",
    "certSha256": "<signing certificate SHA-256>", "apkBytes": 98977, "report": 12345,
    "checks": {
      "f8Install": "PASS", "inPlaceUpgrade": "PASS", "pss": "PASS", "idleCpu": "PASS",
      "battery24h": "PASS", "stability72h": "PASS", "androidMatrix": "PASS", "appMatrix": "PASS",
      "networkAndLifecycle": "PASS", "dohVsDot": "PASS"
    }
  },
  "release": {
    "commit": "<GA SHA>", "tag": "v2.0.0", "ciRun": 67890,
    "payloadSha256": "<reviewed GA APK payload SHA-256>"
  }
}
```

Use the successful `main` CI run for the exact GA commit. Relative to the tested prerelease, GA can change the manifest version fields and documentation. A production difference requires a newly verified prerelease. Before recording approval, build and verify the signed GA candidate from that commit with the release signer. Use `python3 scripts/verify-ga.py --payload-sha256 build/adshield-release.apk` to record the digest of every archived entry by name and contents. The workflow matches the rebuilt signed APK's identity, signer and payload, checks that the remote tag still points at the checked-out commit, and attaches the full published APK checksum. The fixture tests run without creating tags or releases. Signing with the repository's live secrets and the complete GA publication path remain `NOT VERIFIED`.
