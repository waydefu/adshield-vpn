# AdShield Statistics Model & Accounting Contract

Applies from W0 ([#4](https://github.com/waydefu/adshield-vpn/issues/4)) through W5.7 ([#25](https://github.com/waydefu/adshield-vpn/issues/25)).

## 1. Mutually Exclusive Outcomes

Every DNS query handled by `AdShieldVpnService` resolves to **exactly one** outcome (`VpnStateStore.Outcome`):

| Outcome | Meaning | Included in Ratio Denominator? |
| :--- | :--- | :--- |
| `BLOCKED` | Matched active blocklist (not whitelisted, not paused) and NXDOMAIN packet was successfully written to TUN | Yes (numerator + denominator) |
| `ALLOWED` | Not blocked while active, upstream response received, and response packet was successfully written to TUN | Yes (denominator only) |
| `FAILED` | Upstream timeout/error (including a delivered `SERVFAIL`) OR TUN write failure | **No** (tracked and displayed separately) |
| `PAUSED` | Forwarded and delivered while user-initiated 60s pause is active | **No** (tracked and displayed separately) |

## 2. Granularity: Raw Packets vs 1.5s Burst-Deduplicated Events

Android's resolver (`netd`/Bionic) frequently emits `A`, `AAAA`, and `HTTPS` (type 65) packets concurrently for a single hostname lookup.

- **Raw packet counters** (`rawBlocked`, `rawAllowed`, `rawFailed`, `rawPaused`): incremented on every handled DNS packet.
- **Deduplicated lookup events** (`blocked`, `allowed`, `failed`, `paused`): **UI primary metric**. Collapses identical `(outcome, domain)` occurrences within `BURST_DEDUP_WINDOW_MS = 1500 ms` (bounded LRU dedup map, max 64 keys).
- **Cache hit dimension** (`cacheHits`): orthogonal attribute tracked alongside an outcome; a cached response is **never** double-counted as an extra query.

## 3. Block Ratio Formula & Copy Discipline

$$\text{DNS Block Ratio} = \begin{cases} \text{—} & \text{if } \text{blocked} + \text{allowed} = 0 \\ \frac{\text{blocked}}{\text{blocked} + \text{allowed}} \times 100\% & \text{otherwise} \end{cases}$$

- Display rule: `< 10%` shows 1 decimal place (e.g. `2.5%`); `>= 10%` shows rounded integer (e.g. `25%`).
- **Copy redline**: Always label as **DNS 攔截 / DNS 放行 / DNS 攔截比例** — never "真實廣告攔截成功率" or "廣告展示攔截數", because DNS resolution does not map 1:1 to rendered ad impressions.

## 4. Attribution Semantics (W1–W3)

- **Source** means the matched rule's **domain / rule ID / ad network provider / primary category** — **never** the calling Android app UID/package and never an in-app ad placement.
- Unmapped or user-custom blacklisted domains are labeled `Unknown` (never guessed).
- Regional tags on rules are rule metadata annotations, never IP geolocation.

## 5. Accounting & Concurrency Invariants

1. `rawTotal = rawBlocked + rawAllowed + rawFailed + rawPaused >= dedupTotal = blocked + allowed + failed + paused`.
2. `recentQueries.size() <= min(150, dedupTotal)`.
3. Under the same window, counts sum to `blocked` in both breakdowns, including `Unknown` and any `Other` buckets.
4. All counters, dedup state, and the recent ring buffer mutate atomically under a single `stateLock`; `getSnapshot()` returns a consistent point-in-time `StatsSnapshot`, and `clearLogs()` resets all fields atomically.

## 6. Retention and Chart Presentation (W5.5)

- The history keeps up to 30 days and 256 KiB; **全部保留（30日）** selects this retention window. The recent in-memory list holds up to 150 events.
- Persistence folds high-cardinality details into `Other` within the size cap. Rankings affected by folding are marked approximate. Disk writes use an off-lock snapshot and an atomic replacement. A clear epoch prevents a prior snapshot from restoring cleared history.
- Donut sweeps follow the recorded counts. Legend and accessibility labels show `<0.1%` for a positive share below `0.1%`. When slices are narrow, the gap shrinks and touch selection uses the visible sweep; a legend entry can select a slice that is too thin to tap. Provider `Other` is an aggregate and has no provider filter.

## 7. Ordered History Writes (W5.6)

The existing single worker processes lifecycle flush and clear requests. Disk ownership is acquired before capturing a snapshot. Capture and result accounting hold the state lock briefly. Serialization, sync, replacement, and deletion run without that lock. Clear advances the epoch at the time of the request. The worker removes an empty history or atomically replaces it with post-clear data. A failed commit keeps the current state dirty for bounded retry. In-memory changes appear immediately. Persistence is confirmed when the worker commits, so abrupt process loss before that commit remains a device check.

## 8. Rule Block Execution Rate (W5.7)

$$\text{Rule Block Execution Rate} = \frac{\text{ruleBlockWrites}}{\text{ruleBlockAttempts}} \times 100\%$$

- **Meaning**: the share of queries that had to be answered with a rule block and whose block response the app wrote to the local TUN. It does not show that the client received the response, that an ad disappeared, or that all ads were identified. It is **not** an ad blocking rate and is a separate figure from the DNS block ratio.
- **Granularity**: raw DNS queries, counted in `recordQuery` under the same `stateLock` as the raw outcome. Burst deduplication does not apply.
- **Attempt** (`ruleBlockAttempts`): a final decision of `BLOCKED` under the effective policy: direct rule, custom blacklist, or CNAME target match after upstream resolution, including a stale-epoch re-check that ends in a block. It also counts when the block response cannot be built or the TUN write fails. Each query counts once, at final delivery.
- **Write** (`ruleBlockWrites`): an attempt whose block response was written to the TUN. Every raw `BLOCKED` outcome is a write, so live `ruleBlockWrites == rawBlocked`. A failed attempt is recorded as raw `FAILED`, so `ruleBlockAttempts - ruleBlockWrites` is the failure count.
- **Excluded**: whitelist, allowed, paused, upstream errors before a block decision, queries dropped when the worker queue is full, and queries with no parsed domain. When the session closes before or during the write, the delivery is a cancellation and records no outcome, attempt or write. This follows the existing rule for `FAILED`.
- **Invariants**: `0 <= ruleBlockWrites <= ruleBlockAttempts`. Disabled logging records nothing. Clear, day rollover, the 30-day/256 KiB bounds and restart follow sections 5–7.
- **Display**: the fourth stat cell on home and stats, labeled **攔截成功**; `—` with no attempts; `100%` only when no attempt failed. Otherwise the value is rounded **down** to one decimal, so one failure in a billion still shows `99.9%`. Writes, attempts and failures are in the 「統計口徑與細項」 dialog on home and stats. Ranges add counts per day before dividing and never average percentages.
- **History**: each day with attempts adds an `X|yyyy-MM-dd|attempts|writes` line. Readers before W5.7 ignore it. Days written before W5.7 have no `X` line and show `—`; the metric is never derived from `blocked` and old data is not treated as a verified sample. Lines with negative counts or writes above attempts are dropped.
