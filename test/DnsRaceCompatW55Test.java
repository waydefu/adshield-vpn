package com.waydefu.adshield;

import java.io.ByteArrayOutputStream;
import java.net.DatagramSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Deterministic latch-driven concurrency race tests (Issue #18 §3) and VPN/IPv6 compatibility tests (§6.1, §6.4).
 */
public final class DnsRaceCompatW55Test {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void w16(ByteArrayOutputStream o, int v) {
        o.write((v >> 8) & 0xFF);
        o.write(v & 0xFF);
    }

    private static void w32(ByteArrayOutputStream o, long v) {
        o.write((int) ((v >>> 24) & 0xFF));
        o.write((int) ((v >>> 16) & 0xFF));
        o.write((int) ((v >>> 8) & 0xFF));
        o.write((int) (v & 0xFF));
    }

    private static void writeName(ByteArrayOutputStream o, String domain) {
        for (String label : domain.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            o.write(b.length);
            o.write(b, 0, b.length);
        }
        o.write(0);
    }

    private static byte[] buildQuery(int txId, String domain) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        w16(o, txId);
        o.write(0x01); o.write(0x00);
        w16(o, 1); w16(o, 0); w16(o, 0); w16(o, 0);
        writeName(o, domain);
        w16(o, 1); w16(o, 1);
        return o.toByteArray();
    }

    private static byte[] buildAResponse(byte[] query, int ttl, byte lastOctet) {
        DnsPacket.QueryInfo qi = DnsPacket.parseDnsQuestion(query);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(query[0]); o.write(query[1]);
        o.write(0x81); o.write(0x80);
        w16(o, 1); w16(o, 1); w16(o, 0); w16(o, 0);
        o.write(query, 12, qi.questionEndOffset - 12);
        o.write(0xC0); o.write(0x0C);
        w16(o, 1); w16(o, 1); w32(o, ttl); w16(o, 4);
        o.write(10); o.write(0); o.write(0); o.write(lastOctet);
        return o.toByteArray();
    }

    private static void testRuleChangeMidFlightDoesNotPolluteCache() throws Exception {
        DnsCache cache = new DnsCache();
        BlocklistEngine engine = BlocklistEngine.getInstance();
        engine.addUserRulesInMemoryForTest(Collections.emptySet(), Collections.emptySet());

        CountDownLatch enteredUpstream = new CountDownLatch(1);
        CountDownLatch releaseUpstream = new CountDownLatch(1);
        AtomicBoolean paused = new AtomicBoolean(false);
        AtomicInteger closeConnCount = new AtomicInteger(0);

        DnsResolutionCoordinator coord = new DnsResolutionCoordinator(
                cache,
                paused::get,
                engine::match,
                engine::isWhitelisted,
                q -> {
                    enteredUpstream.countDown();
                    try { releaseUpstream.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return buildAResponse(q, 300, (byte) 1);
                },
                closeConnCount::incrementAndGet,
                () -> 1_000_000L,
                3000L);

        byte[] q = buildQuery(0x1111, "race-block.example");
        String key = DnsPacket.extractQueryCacheKey(q);
        AtomicReference<DnsResolutionCoordinator.Decision> res = new AtomicReference<>();
        Thread t1 = new Thread(() -> res.set(coord.resolveUpstream(q, "race-block.example", key)));
        t1.start();

        assertTrue(enteredUpstream.await(2, TimeUnit.SECONDS), "T1 entered upstream");
        // While T1 is in flight: user blacklists domain + invalidates generation
        engine.addUserRulesInMemoryForTest(Collections.emptySet(), Collections.singleton("race-block.example"));
        coord.invalidate(true);
        releaseUpstream.countDown();
        t1.join(3000);

        assertTrue(res.get() != null && res.get().outcome == VpnStateStore.Outcome.BLOCKED,
                "in-flight query re-evaluated under new blacklist -> BLOCKED");
        assertTrue(DnsPacket.getRcode(res.get().dnsResponse) == DnsPacket.RCODE_NXDOMAIN,
                "re-evaluated response is NXDOMAIN");
        assertTrue(cache.size() == 0, "stale response MUST NOT pollute cache after rule change");
        assertTrue(closeConnCount.get() >= 1, "invalidate closed reusable upstream connections");

        engine.addUserRulesInMemoryForTest(Collections.emptySet(), Collections.emptySet());
    }

    private static void testNetworkSwitchNoCrossGenerationCoalesce() throws Exception {
        DnsCache cache = new DnsCache();
        CountDownLatch t1Entered = new CountDownLatch(1);
        CountDownLatch releaseT1 = new CountDownLatch(1);
        AtomicInteger upstreamCalls = new AtomicInteger(0);

        DnsResolutionCoordinator coord = new DnsResolutionCoordinator(
                cache,
                () -> false,
                d -> BlocklistEngine.MatchResult.allowed(),
                d -> false,
                q -> {
                    int call = upstreamCalls.incrementAndGet();
                    if (call == 1) {
                        t1Entered.countDown();
                        try { releaseT1.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        return buildAResponse(q, 300, (byte) 11); // old network answer
                    }
                    return buildAResponse(q, 300, (byte) 22); // new network answer
                },
                () -> {},
                () -> 2_000_000L,
                3000L);

        byte[] q1 = buildQuery(0x2101, "api.switch.test");
        byte[] q2 = buildQuery(0x2102, "api.switch.test");
        String key = DnsPacket.extractQueryCacheKey(q1);

        AtomicReference<DnsResolutionCoordinator.Decision> dec1 = new AtomicReference<>();
        Thread t1 = new Thread(() -> dec1.set(coord.resolveUpstream(q1, "api.switch.test", key)));
        t1.start();
        assertTrue(t1Entered.await(2, TimeUnit.SECONDS), "T1 in-flight on generation 1");

        // Network/upstream switch advances epoch
        coord.invalidate(true);

        // T2 runs on generation 2 while T1 is still blocked -> MUST NOT coalesce with T1
        DnsResolutionCoordinator.Decision dec2 = coord.resolveUpstream(q2, "api.switch.test", key);
        assertTrue(upstreamCalls.get() == 2, "new generation must not coalesce with old generation");
        assertTrue(dec2.dnsResponse[dec2.dnsResponse.length - 1] == 22, "T2 got generation-2 IP (.22)");

        // Release stale T1 -> must NOT overwrite generation-2 cache entry (.22)
        releaseT1.countDown();
        t1.join(3000);
        byte[] cachedAfter = cache.getForQuery(key, q2, 2_001_000L);
        assertTrue(cachedAfter != null && cachedAfter[cachedAfter.length - 1] == 22,
                "stale T1 did NOT overwrite new generation cache (.22)");
    }

    private static void testSameGenerationCoalesceAndPauseResumeRace() throws Exception {
        DnsCache cache = new DnsCache();
        CountDownLatch t1Entered = new CountDownLatch(1);
        CountDownLatch releaseT1 = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger(0);

        DnsResolutionCoordinator coord = new DnsResolutionCoordinator(
                cache,
                () -> false,
                d -> BlocklistEngine.MatchResult.allowed(),
                d -> false,
                q -> {
                    calls.incrementAndGet();
                    t1Entered.countDown();
                    try { releaseT1.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return buildAResponse(q, 120, (byte) 77);
                },
                () -> {},
                () -> 3_000_000L,
                3000L);

        byte[] q1 = buildQuery(0x3101, "coalesce.test");
        byte[] q2 = buildQuery(0x3102, "CoAlEsCe.TeSt");
        String key = DnsPacket.extractQueryCacheKey(q1);
        assertTrue(key.equals(DnsPacket.extractQueryCacheKey(q2)), "same key regardless of casing");

        AtomicReference<DnsResolutionCoordinator.Decision> d1 = new AtomicReference<>();
        AtomicReference<DnsResolutionCoordinator.Decision> d2 = new AtomicReference<>();
        Thread t1 = new Thread(() -> d1.set(coord.resolveUpstream(q1, "coalesce.test", key)));
        t1.start();
        assertTrue(t1Entered.await(2, TimeUnit.SECONDS), "leader entered");

        Thread t2 = new Thread(() -> d2.set(coord.resolveUpstream(q2, "coalesce.test", key)));
        t2.start();
        Thread.sleep(60);
        releaseT1.countDown();
        t1.join(3000);
        t2.join(3000);

        assertTrue(calls.get() == 1, "same-generation duplicate queries coalesced into 1 upstream call");
        assertTrue(DnsPacket.validateResponseMatchesQuery(q1, d1.get().dnsResponse), "leader response valid");
        assertTrue(DnsPacket.validateResponseMatchesQuery(q2, d2.get().dnsResponse), "follower response valid");
        byte[] q2Wire = Arrays.copyOfRange(q2, 12, q2.length);
        byte[] d2Wire = Arrays.copyOfRange(d2.get().dnsResponse, 12, 12 + q2Wire.length);
        assertTrue(Arrays.equals(q2Wire, d2Wire), "follower preserved 0x20 mixed-case QNAME");

        // Pause -> Resume race: starts paused on blocked domain, resumes before upstream returns -> BLOCKED
        DnsCache cache2 = new DnsCache();
        AtomicBoolean paused = new AtomicBoolean(true);
        CountDownLatch pEntered = new CountDownLatch(1);
        CountDownLatch pRelease = new CountDownLatch(1);
        DnsResolutionCoordinator coord2 = new DnsResolutionCoordinator(
                cache2,
                paused::get,
                d -> "ad.paused.test".equals(d)
                        ? BlocklistEngine.MatchResult.customBlocked(d)
                        : BlocklistEngine.MatchResult.allowed(),
                d -> false,
                q -> {
                    pEntered.countDown();
                    try { pRelease.await(3, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return buildAResponse(q, 120, (byte) 5);
                },
                () -> {},
                () -> 4_000_000L,
                3000L);
        byte[] qp = buildQuery(0x4101, "ad.paused.test");
        String kp = DnsPacket.extractQueryCacheKey(qp);
        AtomicReference<DnsResolutionCoordinator.Decision> dp = new AtomicReference<>();
        Thread tp = new Thread(() -> dp.set(coord2.resolveUpstream(qp, "ad.paused.test", kp)));
        tp.start();
        assertTrue(pEntered.await(2, TimeUnit.SECONDS), "paused query entered upstream");
        paused.set(false);
        coord2.invalidate(false);
        pRelease.countDown();
        tp.join(3000);
        assertTrue(dp.get().outcome == VpnStateStore.Outcome.BLOCKED, "resume mid-flight blocks newly active rule");
        assertTrue(cache2.size() == 0, "resume mid-flight does not pollute cache");

        // closeSession unblocks waiting follower cleanly
        CountDownLatch sEntered = new CountDownLatch(1);
        CountDownLatch sHold = new CountDownLatch(1);
        DnsResolutionCoordinator coord3 = new DnsResolutionCoordinator(
                new DnsCache(),
                () -> false,
                d -> BlocklistEngine.MatchResult.allowed(),
                d -> false,
                q -> {
                    sEntered.countDown();
                    try { sHold.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return null;
                },
                () -> {},
                () -> 5_000_000L,
                5000L);
        byte[] qs1 = buildQuery(0x5101, "session.close.test");
        byte[] qs2 = buildQuery(0x5102, "session.close.test");
        String ks = DnsPacket.extractQueryCacheKey(qs1);
        Thread ts1 = new Thread(() -> coord3.resolveUpstream(qs1, "session.close.test", ks));
        ts1.start();
        assertTrue(sEntered.await(2, TimeUnit.SECONDS), "session leader entered");
        AtomicReference<DnsResolutionCoordinator.Decision> ds2 = new AtomicReference<>();
        Thread ts2 = new Thread(() -> ds2.set(coord3.resolveUpstream(qs2, "session.close.test", ks)));
        ts2.start();
        Thread.sleep(60);
        coord3.closeSession();
        ts2.join(1500);
        sHold.countDown();
        ts1.join(1500);
        assertTrue(ds2.get() != null && ds2.get().outcome == VpnStateStore.Outcome.FAILED,
                "closeSession unblocks follower with SERVFAIL/FAILED");
    }

    private static void testSingleAppFailClosedAndScopePolicy() {
        AtomicInteger allowedCalls = new AtomicInteger(0);
        AtomicInteger disallowedCalls = new AtomicInteger(0);

        // Missing single-app target MUST fail closed and NEVER widen to system-wide (0 disallowed calls)
        boolean okMissing = DnsResolutionCoordinator.applyScopePolicy(
                BlocklistEngine.ScopeMode.ONLY,
                "com.nonexistent.app",
                Collections.emptySet(),
                "com.waydefu.adshield",
                pkg -> { allowedCalls.incrementAndGet(); return false; },
                pkg -> { disallowedCalls.incrementAndGet(); return true; });
        assertTrue(!okMissing, "missing single-app target returns false");
        assertTrue(allowedCalls.get() == 1 && disallowedCalls.get() == 0,
                "missing single-app MUST NOT fall back to addDisallowedApplication/system-wide");

        // Empty target in ONLY mode fails closed
        assertTrue(!DnsResolutionCoordinator.applyScopePolicy(
                BlocklistEngine.ScopeMode.ONLY, "", Collections.emptySet(), "com.waydefu.adshield",
                pkg -> true, pkg -> { disallowedCalls.incrementAndGet(); return true; }),
                "empty ONLY target fails closed");
        assertTrue(disallowedCalls.get() == 0, "still zero disallowed calls");

        // EXCLUDE mode disallows self + excluded packages and never calls addAllowed
        Set<String> disallowed = new HashSet<>();
        AtomicInteger allowInExclude = new AtomicInteger(0);
        boolean okExcl = DnsResolutionCoordinator.applyScopePolicy(
                BlocklistEngine.ScopeMode.EXCLUDE,
                "",
                new HashSet<>(Arrays.asList("com.bank.a", "com.bank.b")),
                "com.waydefu.adshield",
                pkg -> { allowInExclude.incrementAndGet(); return true; },
                pkg -> { disallowed.add(pkg); return true; });
        assertTrue(okExcl && allowInExclude.get() == 0 && disallowed.size() == 3
                && disallowed.contains("com.waydefu.adshield") && disallowed.contains("com.bank.a"),
                "EXCLUDE mode enforces mutual exclusivity and self-exclusion");
    }

    private static void testIpv6ExtensionHeadersAndPacketBounds() {
        byte[] q = buildQuery(0x6161, "v6ext.example.com");
        int udpLen = 8 + q.length;

        // 1. IPv6 with Hop-by-Hop (0, 8B) + Destination Options (60, 8B) -> UDP 53
        int extBytes = 16;
        int payloadLen = extBytes + udpLen;
        byte[] pkt = new byte[40 + payloadLen];
        pkt[0] = 0x60;
        pkt[4] = (byte) (payloadLen >> 8);
        pkt[5] = (byte) payloadLen;
        pkt[6] = 0;  // Hop-by-Hop
        pkt[7] = 64;
        pkt[40] = 60; pkt[41] = 0; // Next=DestOpt, len=8B
        pkt[48] = 17; pkt[49] = 0; // Next=UDP, len=8B
        int u = 56;
        pkt[u] = 0x30; pkt[u + 1] = 0x39;
        pkt[u + 2] = 0; pkt[u + 3] = 53;
        pkt[u + 4] = (byte) (udpLen >> 8); pkt[u + 5] = (byte) udpLen;
        System.arraycopy(q, 0, pkt, u + 8, q.length);

        DnsPacket.ParsedUdpPacket parsed = DnsPacket.parseIncomingDns(pkt, pkt.length);
        assertTrue(parsed != null && parsed.ipVersion == 6 && "v6ext.example.com".equals(parsed.queryDomain),
                "IPv6 Hop-by-Hop + DestOpt -> UDP parsed");

        // 2. IPv6 Fragment header (44): fragmented (M=1) MUST be rejected, atomic (offset=0, M=0) accepted
        int fragPayload = 8 + udpLen;
        byte[] fragPkt = new byte[40 + fragPayload];
        fragPkt[0] = 0x60; fragPkt[4] = (byte) (fragPayload >> 8); fragPkt[5] = (byte) fragPayload;
        fragPkt[6] = 44; fragPkt[7] = 64;
        fragPkt[40] = 17; // Next=UDP
        fragPkt[43] = 0x01; // M=1 fragmented!
        fragPkt[48] = 0x30; fragPkt[49] = 0x39; fragPkt[50] = 0; fragPkt[51] = 53;
        fragPkt[52] = (byte) (udpLen >> 8); fragPkt[53] = (byte) udpLen;
        System.arraycopy(q, 0, fragPkt, 56, q.length);
        assertTrue(DnsPacket.parseIncomingDns(fragPkt, fragPkt.length) == null, "IPv6 M=1 fragment rejected");
        fragPkt[43] = 0x00; // unfragmented atomic header
        assertTrue(DnsPacket.parseIncomingDns(fragPkt, fragPkt.length) != null, "IPv6 atomic fragment header accepted");

        // 3. IPv6 Hop-by-Hop + TCP SYN 53 -> valid 60-byte IPv6 TCP RST+ACK
        byte[] syn6Ext = new byte[40 + 8 + 20];
        syn6Ext[0] = 0x60; syn6Ext[5] = 28; syn6Ext[6] = 0; syn6Ext[7] = 64;
        syn6Ext[40] = DnsPacket.PROTO_TCP; syn6Ext[41] = 0;
        syn6Ext[48] = (byte) 0xC0; syn6Ext[49] = 0x05;
        syn6Ext[50] = 0; syn6Ext[51] = 53;
        syn6Ext[55] = 77;
        syn6Ext[60] = 0x50; syn6Ext[61] = 0x02; // SYN
        byte[] rst = DnsPacket.buildTcpResetIfSynToDns(syn6Ext, syn6Ext.length);
        assertTrue(rst != null && rst.length == 60 && (rst[53] & 0xFF) == 0x14, "IPv6 ext header TCP SYN -> RST+ACK");

        // 4. Truncated IPv6 extension header and IPv4 fragment MUST return null safely
        byte[] badExt = new byte[48];
        badExt[0] = 0x60; badExt[5] = 8; badExt[6] = 0;
        badExt[40] = 17; badExt[41] = (byte) 0xFF; // claims >2000 bytes ext header
        assertTrue(DnsPacket.parseIncomingDns(badExt, badExt.length) == null, "overflow IPv6 ext header rejected");

        byte[] v4Frag = new byte[20 + udpLen];
        v4Frag[0] = 0x45; v4Frag[2] = (byte) (v4Frag.length >> 8); v4Frag[3] = (byte) v4Frag.length;
        v4Frag[6] = 0x20; // MF=1
        v4Frag[8] = 64; v4Frag[9] = 17;
        v4Frag[20] = 0x30; v4Frag[21] = 0x39; v4Frag[22] = 0; v4Frag[23] = 53;
        v4Frag[24] = (byte) (udpLen >> 8); v4Frag[25] = (byte) udpLen;
        System.arraycopy(q, 0, v4Frag, 28, q.length);
        assertTrue(DnsPacket.parseIncomingDns(v4Frag, v4Frag.length) == null, "IPv4 MF=1 fragment rejected");
    }

    private static void testSessionCallbacks() throws InterruptedException {
        ArrayDeque<Runnable> mainQueue = new ArrayDeque<>();
        VpnSessionEvents<Object> sessions = new VpnSessionEvents<>(mainQueue::add);
        Object old = new Object();
        Object restarted = new Object();
        Object rebuilt = new Object();
        AtomicInteger globals = new AtomicInteger();
        sessions.set(old);
        Thread reader = new Thread(() -> sessions.post(old, globals::incrementAndGet));
        reader.start();
        reader.join();
        sessions.set(null); // Stop.
        sessions.set(restarted);
        mainQueue.remove().run();
        assertTrue(globals.get() == 0, "late TUN failure cannot stop a restarted session");
        Thread revoke = new Thread(() -> sessions.post(restarted, globals::incrementAndGet));
        revoke.start();
        revoke.join();
        sessions.set(rebuilt); // Scope replacement before a pending revoke is processed.
        mainQueue.remove().run();
        assertTrue(globals.get() == 0, "old scope revoke cannot stop the active session");
        sessions.post(rebuilt, globals::incrementAndGet);
        mainQueue.remove().run();
        assertTrue(globals.get() == 1, "current revoke reaches lifecycle handler");
    }

    private static void testRetiredResolver() {
        AtomicInteger sockets = new AtomicInteger();
        UpstreamDnsResolver resolver = new UpstreamDnsResolver(new UpstreamDnsResolver.SocketProtector() {
            public boolean protectUdp(DatagramSocket socket) { sockets.incrementAndGet(); return false; }
            public boolean protectTcp(Socket socket) { sockets.incrementAndGet(); return false; }
        });
        byte[] query = new byte[12];
        long oldGeneration = resolver.getDotGeneration();
        resolver.closeConnections();
        assertTrue(resolver.resolve(UpstreamDnsResolver.Mode.CUSTOM_DOT, "127.0.0.1#dns.localtest", query, oldGeneration) == null,
                "a caller delayed before opening its socket cannot enter the new generation");
        resolver.shutdown();
        resolver.closeConnections();
        assertTrue(resolver.queryDot("127.0.0.1", 853, "dns.localtest", query) == null && sockets.get() == 0,
                "retired session never reopens a socket");
    }

    public static void main(String[] args) throws Exception {
        testRuleChangeMidFlightDoesNotPolluteCache();
        testNetworkSwitchNoCrossGenerationCoalesce();
        testSameGenerationCoalesceAndPauseResumeRace();
        testSingleAppFailClosedAndScopePolicy();
        testSessionCallbacks();
        testRetiredResolver();
        testIpv6ExtensionHeadersAndPacketBounds();
        System.out.println("ALL_DNS_RACE_COMPAT_W55_TESTS_PASS");
    }
}
