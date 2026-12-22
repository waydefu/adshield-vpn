# AdShield Architecture Contract (v2.0 Roadmap)

Canonical source: GitHub Issue [#3](https://github.com/waydefu/adshield-vpn/issues/3).

## Product Identity

AdShield is an ultra-lightweight, low-battery, rootless Android local DNS ad & privacy blocker.

## Immutable Redlines

1. **Stack & Build**:
   - Pure Java + Android Platform SDK only (`minSdk=26`, `targetSdk=34`).
   - **Zero** third-party runtime dependencies or libraries.
   - Preserve the Gradle-free shell build (`./build.sh`: `aapt2` → `javac` → JVM tests → `d8` → `zipalign` → `apksigner`).
   - **No** Rust, C, C++, or JNI.
   - **No** external charting libraries, SQLite/Room/ORM databases, or heavy UI frameworks; charts use native Android `Canvas` / `View`.
2. **Networking & Routing**:
   - Strictly **DNS-only split routing**: route ONLY virtual DNS endpoints (`10.111.222.2/32` and `fd00:1:fd00:1:fd00:1:fd00:2/128`) into the TUN interface.
   - **Zero** non-DNS traffic capture; never add `0.0.0.0/0` or `::/0`.
   - **No** full-traffic VPN, HTTPS MITM, or user CA certificate installation.
   - **TCP boundary (W4 decision)**: Upstream DNS-over-TCP fallback (RFC 1035 §4.2.2) is fully implemented over protected sockets when upstream UDP answers have `TC=1`. Inbound DNS-over-TCP to the virtual TUN IP (`10.111.222.2:53` / `fd00:...2:53`) is **explicitly unsupported** to avoid embedding a userspace TCP stack under the zero-dependency and APK size redlines; inbound TCP SYN packets to port 53 receive an immediate `RST+ACK` so clients fail fast without stalling.
3. **Rules & Privacy**:
   - Curated domain rules (1,000–2,000 entries as a reference ceiling, not a quantity KPI); no mega-subscription lists.
   - **Manual-only** rule update check, user-confirmed download, atomic hot-swap, and rollback. **Zero** background rule updates or periodic polling.
   - Downloaded rules live in `rules_store/active_snapshot.txt` and `previous_snapshot.txt`. Each file holds one digest, the version and the rules, and is replaced by a single rename. Update, rollback and reset share one lock with the live swap. No active file means built-in rules: reset survives a restart and keeps the previous version for an explicit rollback only. Boot reads the previous version only when the active file is damaged, and the settings page says so. Two-file stores from `2.0.0-rc11` and earlier migrate on boot.
   - **Zero** telemetry, analytics SDKs, or automatic upload of user DNS logs.
   - Android backup and device-transfer rules exclude app data. DNS upstream sockets require successful VPN protection, and encrypted lookups verify TLS identity and fail closed. A session owns its resolver, cache and I/O. DoT serializes framing and cancels the protected TCP transport on invalidation.
   - Local signing keys live outside the build directory. GA releases require a supplied release key and acceptance matched to the tagged source and APK payload. Keep the package identity and signer consistent across upgrades.
4. **Bounded Resources**:
   - Every cache, thread pool, queue, ring buffer, and persisted summary must have an explicit upper bound.

## Preserved Existing Capabilities

- System-wide DNS filtering, per-app exclusions, and single-app targeting (`addAllowedApplication` / `addDisallowedApplication`). A missing single-app target stops startup. The target must be an app with a launcher icon: the manifest declares visibility for those only (`<queries>`, no permission).
- Quick Settings Tile (`AdShieldTileService`) synced with service state.
- Temporary 60-second pause with countdown and automatic resume.
- Persistent user whitelist (highest priority) and custom blacklist. Both lists are one immutable value (`UserLists`), so a lookup sees the old lists or the new ones, never a mix. Together they hold at most 5,000 domains; an import is limited to 512 KiB, 20,000 lines and 1,000 characters per line, and going over a limit changes nothing. An import is checked in the background and previewed before it is merged or replaces the lists. If the same text allows and blocks a domain, the last line wins; an imported line also wins over the current lists. A larger list from an older version stays fully in force but cannot grow; it can be exported, trimmed and imported with "replace".
- Private DNS conflict detection (`Settings.Global` `private_dns_mode=hostname`).

## Provisional Resource Targets (Verified per PR / Device Gate)

| Metric | Target | Definition |
| :--- | :--- | :--- |
| Signed APK size | Ideal `<= 120,000 bytes`; hard limit `<= 160,000 bytes` since the 3D home core (owner decision, 2026-12-22, [#26](https://github.com/waydefu/adshield-vpn/issues/26)) | Aligned, v2/v3 signed release APK (`stat -c%s`). CI and release fail above the hard limit; above the ideal they report the excess, which needs a stated reason. W5.7 to `2.0.0-rc12` used `<= 153,600 bytes`; W0–W5.6 used `<= 100 KiB` (`102,400 bytes`). |
| Memory (PSS) | `<= 70 MB` in the background, with no sustained growth over 72 hours (owner decision, 2026-12-22) | `dumpsys meminfo com.waydefu.adshield` TOTAL PSS, which includes swap, with protection on and the app not in front. Replaces `<= 25 MB`; see the [measurements](BENCHMARKS.md#memory-target-2026-12-22). |
| Idle avg CPU | `<= 0.1%` | `/proc/<pid>/stat` CPU delta over idle window (see [BENCHMARKS.md](BENCHMARKS.md)) |
| Rule match P99 | `<= 1.0 ms` | 100,000 mixed lookups (`RuleMatchBenchmark`) |
| 24h idle extra battery | `<= 0.5` percentage points | Paired on/off test on POCO F8 Ultra |
| Stability | `>= 72 hours` | Continuous active VPN without crash/disconnect |
| Non-DNS capture / BG updates / 3P runtime deps | `0` | Static + runtime verification |
