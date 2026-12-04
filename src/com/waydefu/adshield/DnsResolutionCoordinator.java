package com.waydefu.adshield;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Pure-Java epoch/generation coordinator for DNS filtering, caching, and in-flight coalescing.
 * Prevents stale in-flight upstream responses from polluting cache after rule/list/category/pause/
 * upstream/network/session changes, prevents cross-generation coalescing, and re-evaluates the latest
 * rules before delivering stale-epoch results.
 */
public final class DnsResolutionCoordinator {

    public static final int MAX_INFLIGHT_COALESCE = 64;

    public static final class Decision {
        public final byte[] dnsResponse;
        public final VpnStateStore.Outcome outcome;
        public final BlocklistEngine.MatchResult match;
        public final boolean cacheHit;

        public Decision(
                byte[] dnsResponse,
                VpnStateStore.Outcome outcome,
                BlocklistEngine.MatchResult match,
                boolean cacheHit) {
            this.dnsResponse = dnsResponse;
            this.outcome = outcome;
            this.match = match;
            this.cacheHit = cacheHit;
        }
    }

    private final DnsCache dnsCache;
    private final AtomicLong epoch = new AtomicLong(1L);
    private final ConcurrentHashMap<String, CompletableFuture<byte[]>> inFlight = new ConcurrentHashMap<>();
    private final BooleanSupplier isPausedSupplier;
    private final Function<String, BlocklistEngine.MatchResult> matcher;
    private final Predicate<String> whitelistChecker;
    @FunctionalInterface
    interface Upstream {
        byte[] resolve(long epoch, byte[] query);
    }

    private final Upstream upstreamFn;
    private final Runnable closeConnectionsFn;
    private final LongSupplier clockMs;
    private final long coalesceWaitMs;

    public DnsResolutionCoordinator(
            DnsCache dnsCache,
            BooleanSupplier isPausedSupplier,
            Function<String, BlocklistEngine.MatchResult> matcher,
            Predicate<String> whitelistChecker,
            Function<byte[], byte[]> upstreamFn,
            Runnable closeConnectionsFn,
            LongSupplier clockMs,
            long coalesceWaitMs) {
        this(dnsCache, isPausedSupplier, matcher, whitelistChecker, (ignored, query) -> upstreamFn.apply(query),
                closeConnectionsFn, clockMs, coalesceWaitMs);
    }

    DnsResolutionCoordinator(
            DnsCache dnsCache,
            BooleanSupplier isPausedSupplier,
            Function<String, BlocklistEngine.MatchResult> matcher,
            Predicate<String> whitelistChecker,
            Upstream upstreamFn,
            Runnable closeConnectionsFn,
            LongSupplier clockMs,
            long coalesceWaitMs) {
        this.dnsCache = dnsCache;
        this.isPausedSupplier = isPausedSupplier;
        this.matcher = matcher;
        this.whitelistChecker = whitelistChecker;
        this.upstreamFn = upstreamFn;
        this.closeConnectionsFn = closeConnectionsFn;
        this.clockMs = clockMs;
        this.coalesceWaitMs = coalesceWaitMs;
    }

    public long getEpoch() {
        return epoch.get();
    }

    /**
     * Atomically advances generation epoch, clears cache, detaches old in-flight entries so new requests
     * never coalesce with a previous generation, and optionally closes reusable upstream sockets.
     */
    public long invalidate(boolean closeConnections) {
        long next = dnsCache.clearAndBumpEpoch(epoch);
        inFlight.clear();
        if (closeConnections && closeConnectionsFn != null) {
            closeConnectionsFn.run();
        }
        return next;
    }

    /**
     * Cancels all pending in-flight waiters and advances epoch when closing/rebuilding a VPN session.
     */
    public void closeSession() {
        dnsCache.clearAndBumpEpoch(epoch);
        for (CompletableFuture<byte[]> f : inFlight.values()) {
            f.complete(null);
        }
        inFlight.clear();
        if (closeConnectionsFn != null) {
            closeConnectionsFn.run();
        }
    }

    /**
     * Non-blocking fast path (TUN reader thread): direct rule block or valid cache hit.
     * Returns null when upstream resolution is required.
     */
    public Decision tryFastPath(byte[] dnsQuery, String domain, String cacheKey) {
        if (isPausedSupplier.getAsBoolean()) {
            return null;
        }
        if (domain != null) {
            BlocklistEngine.MatchResult match = matcher.apply(domain);
            if (match != null && match.blocked) {
                return new Decision(
                        DnsPacket.buildNxDomainResponse(dnsQuery),
                        VpnStateStore.Outcome.BLOCKED,
                        match,
                        false);
            }
        }
        if (cacheKey != null) {
            byte[] cached = dnsCache.getForQuery(cacheKey, dnsQuery, clockMs.getAsLong());
            if (cached != null) {
                return new Decision(cached, VpnStateStore.Outcome.ALLOWED, null, true);
            }
        }
        return null;
    }

    /**
     * Worker-thread upstream resolution with same-generation coalescing, strict validation,
     * post-upstream re-evaluation on epoch change, and atomic epoch-guarded cache insertion.
     */
    public Decision resolveUpstream(byte[] dnsQuery, String domain, String cacheKey) {
        long startEpoch = epoch.get();
        boolean startPaused = isPausedSupplier.getAsBoolean();

        // Re-check fast path in case rules/cache changed while waiting in worker queue
        if (!startPaused) {
            if (domain != null) {
                BlocklistEngine.MatchResult match = matcher.apply(domain);
                if (match != null && match.blocked) {
                    return new Decision(
                            DnsPacket.buildNxDomainResponse(dnsQuery),
                            VpnStateStore.Outcome.BLOCKED,
                            match,
                            false);
                }
            }
            if (cacheKey != null) {
                byte[] cached = dnsCache.getForQuery(cacheKey, dnsQuery, clockMs.getAsLong());
                if (cached != null) {
                    return new Decision(cached, VpnStateStore.Outcome.ALLOWED, null, true);
                }
            }
        }

        String coalesceKey = (cacheKey != null) ? (startEpoch + "|" + cacheKey) : null;
        byte[] upstreamResp = resolveWithCoalescing(startEpoch, dnsQuery, coalesceKey);
        if (upstreamResp == null || upstreamResp.length < 12) {
            return new Decision(
                    DnsPacket.buildServFailResponse(dnsQuery),
                    VpnStateStore.Outcome.FAILED,
                    null,
                    false);
        }

        byte[] tailored = DnsPacket.rewriteResponseForQuery(upstreamResp, dnsQuery, 0);
        if (!DnsPacket.validateResponseMatchesQuery(dnsQuery, tailored)) {
            return new Decision(
                    DnsPacket.buildServFailResponse(dnsQuery),
                    VpnStateStore.Outcome.FAILED,
                    null,
                    false);
        }

        if (DnsPacket.isErrorRcode(tailored)) {
            return new Decision(tailored, VpnStateStore.Outcome.FAILED, null, false);
        }

        long curEpoch = epoch.get();
        boolean curPaused = isPausedSupplier.getAsBoolean();
        boolean staleEpoch = (curEpoch != startEpoch);

        // Always enforce latest filtering policy before delivering (and re-check direct rule if epoch advanced)
        if (!curPaused && domain != null) {
            if (staleEpoch) {
                BlocklistEngine.MatchResult latestDirect = matcher.apply(domain);
                if (latestDirect != null && latestDirect.blocked) {
                    return new Decision(
                            DnsPacket.buildNxDomainResponse(dnsQuery),
                            VpnStateStore.Outcome.BLOCKED,
                            latestDirect,
                            false);
                }
            }
            if (!whitelistChecker.test(domain)) {
                List<String> cnames = DnsPacket.extractCnameTargets(tailored);
                for (String cname : cnames) {
                    BlocklistEngine.MatchResult cnameMatch = matcher.apply(cname);
                    if (cnameMatch != null && cnameMatch.blocked) {
                        return new Decision(
                                DnsPacket.buildNxDomainResponse(dnsQuery),
                                VpnStateStore.Outcome.BLOCKED,
                                cnameMatch,
                                false);
                    }
                }
            }
        }

        // Only insert into cache when epoch is unchanged AND not paused (atomically verified inside DnsCache)
        if (!staleEpoch && !curPaused && cacheKey != null) {
            dnsCache.putIfEpoch(cacheKey, tailored, clockMs.getAsLong(), epoch, startEpoch);
        }

        VpnStateStore.Outcome outcome = curPaused
                ? VpnStateStore.Outcome.PAUSED
                : VpnStateStore.Outcome.ALLOWED;
        return new Decision(tailored, outcome, null, false);
    }

    /**
     * Pure-Java scope-application helper enforcing Android allow/disallow mutual exclusivity and fail-closed
     * single-app semantics: if ScopeMode.ONLY target is missing/not installed, returns false and NEVER widens
     * protection to system-wide.
     */
    public static boolean applyScopePolicy(
            BlocklistEngine.ScopeMode scopeMode,
            String targetPkg,
            Set<String> excludedPackages,
            String selfPkg,
            Predicate<String> addAllowed,
            Predicate<String> addDisallowed) {
        if (scopeMode == BlocklistEngine.ScopeMode.ONLY) {
            if (targetPkg == null || targetPkg.isEmpty()) {
                return false;
            }
            return addAllowed.test(targetPkg);
        }
        if (selfPkg != null && !selfPkg.isEmpty()) {
            addDisallowed.test(selfPkg);
        }
        if (scopeMode == BlocklistEngine.ScopeMode.EXCLUDE && excludedPackages != null) {
            for (String pkg : excludedPackages) {
                if (pkg != null && !pkg.isEmpty()) {
                    addDisallowed.test(pkg);
                }
            }
        }
        return true;
    }

    private byte[] resolveWithCoalescing(long startEpoch, byte[] dnsQuery, String coalesceKey) {
        if (coalesceKey == null || inFlight.size() >= MAX_INFLIGHT_COALESCE) {
            return upstreamFn.resolve(startEpoch, dnsQuery);
        }
        CompletableFuture<byte[]> newFuture = new CompletableFuture<>();
        CompletableFuture<byte[]> existing = inFlight.putIfAbsent(coalesceKey, newFuture);
        if (existing != null) {
            try {
                return existing.get(coalesceWaitMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                return null;
            }
        }
        byte[] resp = null;
        try {
            resp = upstreamFn.resolve(startEpoch, dnsQuery);
            return resp;
        } finally {
            newFuture.complete(resp);
            inFlight.remove(coalesceKey, newFuture);
        }
    }
}
