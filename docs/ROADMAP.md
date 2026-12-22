# AdShield v2.0 Roadmap & Wave Tracker

Parent tracking issue: [#3](https://github.com/waydefu/adshield-vpn/issues/3).

| Wave | Issue | Scope | Status | Evidence |
| :--- | :--- | :--- | :--- | :--- |
| W0 | [#4](https://github.com/waydefu/adshield-vpn/issues/4) | Governance audit, stats contract & copy fix, concurrency hardening, v1.0.2 baseline & rule inventory | Done (device metrics NOT VERIFIED) | PR #11 (`9e230e3`) |
| W1 | [#5](https://github.com/waydefu/adshield-vpn/issues/5) | Curated rules with provider/category tags, manual HTTPS update, SHA-256 verification, atomic swap & rollback | Done (device tests NOT VERIFIED) | PR #12 (`5f996be`) |
| W2 | [#6](https://github.com/waydefu/adshield-vpn/issues/6) | Lightweight stats core, provider/category attribution, bounded local daily/hourly persistence | Done (device tests NOT VERIFIED) | PR #13 (`4b2c297`) |
| W3 | [#7](https://github.com/waydefu/adshield-vpn/issues/7) | Native Android Canvas/View stats dashboard (donut charts, Top-10, 1d/7d/30d trends, a11y) | Done (device tests NOT VERIFIED) | PR #14 (`d4e67b9`) |
| W4 | [#8](https://github.com/waydefu/adshield-vpn/issues/8) | Bounded TTL DNS cache, TCP fallback audit/impl, CNAME chain filtering, IPv6/malformed packet hardening | Done (device tests NOT VERIFIED) | PR #15 (`7e75197`) |
| W5 | [#9](https://github.com/waydefu/adshield-vpn/issues/9) | Platform TLS DoH/DoT encrypted upstream (no silent plaintext fallback), multi-app exclude, import/export | Done (device tests NOT VERIFIED) | PR #16 (`4e298be`) |
| W5.5 | [#18](https://github.com/waydefu/adshield-vpn/issues/18) | DNS security/cache, rules and network switch races, local stats/privacy, chart accuracy, APK signing and upgrade | Source and host acceptance in #18. W5.5 blocks GA until that issue is closed. | PRs [#19](https://github.com/waydefu/adshield-vpn/pull/19), [#20](https://github.com/waydefu/adshield-vpn/pull/20), [#21](https://github.com/waydefu/adshield-vpn/pull/21) and [#22](https://github.com/waydefu/adshield-vpn/pull/22) (`2.0.0-rc2`) |
| W5.6 | [#23](https://github.com/waydefu/adshield-vpn/issues/23) | DoT cancellation, ordered history writes, VPN session isolation, DoH/DoT evidence and GA gating | RC3 source and host acceptance tracked in #23 | `docs/W6_AUDIT_AND_ACCEPTANCE.md`, `docs/BENCHMARKS.md` |
| W5.7 | [#25](https://github.com/waydefu/adshield-vpn/issues/25) | Rule block execution rate, raw-query counters, history compatibility, APK budget (ideal 120,000 B, hard 153,600 B) | `2.0.0-rc4` host acceptance tracked in #25 | `docs/STATS_MODEL.md` §8, `docs/BENCHMARKS.md` |
| W5.8 | [#26](https://github.com/waydefu/adshield-vpn/issues/26) | 3D home core: `CoreStaticView` as real geometry ([prototype](../prototype/core-3d/README.md)), owner visual decision, then home integration. Replaces the seven-layer OBSIDIAN CORE IV direction (owner decision, 2026-12-22) | Integrated by PR [#50](https://github.com/waydefu/adshield-vpn/pull/50); ships from `2.0.0-rc13`. The owner approved the look and put it into v2.0.0 on 2026-12-22, which replaces the 2026-12-12 deferral ([#10 record](https://github.com/waydefu/adshield-vpn/issues/10#issuecomment-7648042320)). `CoreStaticView` stays as the fallback. APK hard limit raised to 160,000 B | #26 |
| W6 | [#10](https://github.com/waydefu/adshield-vpn/issues/10) | POCO F8 Ultra device acceptance, security audit, and v2.0 release gate | GA blocked on #18, #23, #25 and required device acceptance. #26 is not a v2.0 prerequisite | `docs/W6_AUDIT_AND_ACCEPTANCE.md` |

## Execution Rules

- Each wave must pass local build, JVM tests, CI `build-and-test`, and a diff self-review before moving to the next wave.
- Any real-device metric not executed on hardware must be recorded as `NOT VERIFIED`; CI green never substitutes for device acceptance.
