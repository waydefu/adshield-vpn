# AdShield Documentation Index

| Document | Purpose |
| :--- | :--- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | Immutable v2.0 architectural contract, hard redlines, and preserved features (#3) |
| [ROADMAP.md](ROADMAP.md) | W0–W6 phased (including W5.5–W5.8) execution plan, dependency gates, and evidence ledger (#3–#10, #25, #26) |
| [STATS_MODEL.md](STATS_MODEL.md) | Mutually exclusive outcomes, raw vs dedup granularity, ratio formula, rule block execution rate, and invariants (#4, #6, #25) |
| [BENCHMARKS.md](BENCHMARKS.md) | v1.0.2/W0–W5.6 baselines, reproducible measurement methodology, Android 8–16 matrix, and rule inventory (#4, #10) |
| [design/OBSIDIAN_CORE_IV_RESEARCH.md](design/OBSIDIAN_CORE_IV_RESEARCH.md) | OBSIDIAN CORE IV references, licenses, 0mix section time codes, seven-layer spec, timeline, prototype measurements and open risks (#26) |
| [W6_AUDIT_AND_ACCEPTANCE.md](W6_AUDIT_AND_ACCEPTANCE.md) | W6 audit, Ponytail debt, device acceptance and GA release evidence (#10) |
| [../README.md](../README.md) | User overview, installation, signing and upgrades |
| [../CONTRIBUTING.md](../CONTRIBUTING.md) | Contribution & PR guidelines |
| [../SECURITY.md](../SECURITY.md) | Privacy model and vulnerability reporting |

## Repository Governance Snapshot (Verified in W0)

- **Default branch**: `main` (protected: PR required, strict required check `CI / build-and-test`, conversation resolution required, force-push and branch deletion disabled).
- **Merge policy**: `allow_auto_merge=true`, `delete_branch_on_merge=true`, squash/rebase enabled, merge commits disabled.
- **Issue workflow**: Structured YAML templates (`bug_report.yml`, `blocklist_rule.yml`, `feature_request.yml`) + private security advisory link.
- **CI gates**: Repository hygiene (no keystores/APKs tracked), blocklist syntax/uniqueness lint, nine JVM test suites, rule-match P99 latency check (`<= 1.0 ms`), signed APK v2/v3 verification, signer reuse and version-code monotonicity, and signed APK size budget check (hard limit `<= 153,600 bytes`, ideal `<= 120,000 bytes`, since W5.7 #25; `<= 102,400 bytes` before).

## Ponytail Skill Status Record

- **Host environment (Antigravity / AGY)**: Automatic Ponytail host-hook activation remains **NOT VERIFIED**.
- **Manual adherence**: Authoritative Ponytail skill documents (`ponytail`, `ponytail-review`, `ponytail-audit`, `ponytail-gain`, `ponytail-debt`) located at `/root/.hermes/plugins/ponytail/skills/` were read and applied manually for minimal-diff design, diff self-review, and `shortcut:` debt discipline. Single-agent self-review is never presented as independent review.
