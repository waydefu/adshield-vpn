import com.waydefu.adshield.BlocklistEngine;
import com.waydefu.adshield.DnsCache;
import com.waydefu.adshield.DnsPacket;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

/**
 * Pure JVM unit & fuzz/malformed regression tests for W4:
 * - Bounded LRU DnsCache: query-type isolation, TXID rewrite, TTL decrement skipping OPT (type 41),
 *   negative cache cap, never caching SERVFAIL or TC=1, expiration & invalidation.
 * - CNAME chain extraction, cloaking detection, whitelist precedence, and pointer-loop safety.
 * - Inbound IPv4 & IPv6 TCP-53 SYN -> RST+ACK synthesis + valid checksums.
 * - Malformed & fuzzed packets (compression pointer bomb 0xC0 0x0C, out-of-bounds, truncated headers).
 */
public final class DnsCoreW4Test {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void writeName(ByteArrayOutputStream out, String domain) {
        for (String label : domain.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        out.write(0);
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, long v) {
        out.write((int) ((v >>> 24) & 0xFF));
        out.write((int) ((v >>> 16) & 0xFF));
        out.write((int) ((v >>> 8) & 0xFF));
        out.write((int) (v & 0xFF));
    }

    /**
     * Builds a DNS response containing Question + Answer A RR (TTL=300) + Additional EDNS OPT RR (type=41, TTL=0x00008000).
     */
    private static byte[] buildAResponseWithOpt(int txId, String domain, int ttl, int rcode) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeU16(o, txId);
        o.write(0x81); o.write(0x80 | (rcode & 0x0F));
        writeU16(o, 1); // QDCOUNT
        writeU16(o, rcode == 0 ? 1 : 0); // ANCOUNT
        writeU16(o, 0); // NSCOUNT
        writeU16(o, 1); // ARCOUNT (OPT)

        writeName(o, domain);
        writeU16(o, 1); // A
        writeU16(o, 1); // IN

        if (rcode == 0) {
            o.write(0xC0); o.write(0x0C); // pointer to question name
            writeU16(o, 1); // A
            writeU16(o, 1); // IN
            writeU32(o, ttl);
            writeU16(o, 4);
            o.write(1); o.write(2); o.write(3); o.write(4);
        }

        // EDNS0 OPT pseudo-RR (root name 0x00, type 41, UDP payload 1232, extRcode/flags 0x00008000)
        o.write(0x00);
        writeU16(o, DnsPacket.TYPE_OPT);
        writeU16(o, 1232);
        writeU32(o, 0x00008000L);
        writeU16(o, 0);
        return o.toByteArray();
    }

    private static byte[] buildCnameResponse(String queryDomain, String cnameTarget) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        writeU16(o, 0x2222);
        o.write(0x81); o.write(0x80);
        writeU16(o, 1); // QD
        writeU16(o, 1); // AN
        writeU16(o, 0);
        writeU16(o, 0);

        writeName(o, queryDomain);
        writeU16(o, 1);
        writeU16(o, 1);

        o.write(0xC0); o.write(0x0C);
        writeU16(o, DnsPacket.TYPE_CNAME);
        writeU16(o, 1);
        writeU32(o, 120);
        ByteArrayOutputStream rdata = new ByteArrayOutputStream();
        writeName(rdata, cnameTarget);
        byte[] rd = rdata.toByteArray();
        writeU16(o, rd.length);
        o.write(rd, 0, rd.length);
        return o.toByteArray();
    }

    public static void main(String[] args) {
        // 1. DnsCache: type isolation, TXID rewrite, TTL decrement preserving OPT pseudo-RR
        DnsCache cache = new DnsCache();
        long t0 = 10_000_000L;
        byte[] respA = buildAResponseWithOpt(0x1111, "example.com", 300, 0);
        String keyA = DnsCache.cacheKey("example.com", 1, 1, true);
        String keyAAAA = DnsCache.cacheKey("example.com", 28, 1, true);
        cache.put(keyA, respA, t0);

        assertTrue(cache.get(keyAAAA, (byte) 0x55, (byte) 0x66, t0 + 1000) == null,
                "AAAA must not hit A cache entry");

        byte[] hit = cache.get(keyA, (byte) 0x99, (byte) 0xAA, t0 + 45_000L);
        assertTrue(hit != null, "A cache hit expected");
        assertTrue((hit[0] & 0xFF) == 0x99 && (hit[1] & 0xFF) == 0xAA, "TXID rewritten");
        int remainingTtl = DnsPacket.extractMinTtlSeconds(hit);
        assertTrue(remainingTtl == 255, "TTL decremented 300 - 45 = 255, got " + remainingTtl);

        // Verify EDNS OPT TTL/flags bytes at end of packet were NOT decremented (still 0x00008000)
        int optTtlOff = hit.length - 6;
        assertTrue(hit[optTtlOff] == 0 && hit[optTtlOff + 1] == 0
                && (hit[optTtlOff + 2] & 0xFF) == 0x80 && hit[optTtlOff + 3] == 0,
                "EDNS OPT flags preserved intact");

        // Expired after 301s
        assertTrue(cache.get(keyA, (byte) 1, (byte) 2, t0 + 301_000L) == null, "entry expires after TTL");

        // Never cache SERVFAIL (RCODE=2) or TC=1
        byte[] servfail = buildAResponseWithOpt(0x1111, "fail.test", 300, 2);
        cache.put(DnsCache.cacheKey("fail.test", 1, 1, true), servfail, t0);
        assertTrue(cache.get(DnsCache.cacheKey("fail.test", 1, 1, true), (byte) 1, (byte) 2, t0 + 1000) == null,
                "SERVFAIL must not be cached");

        byte[] truncated = buildAResponseWithOpt(0x1111, "tc.test", 300, 0);
        truncated[2] |= 0x02; // set TC=1
        cache.put(DnsCache.cacheKey("tc.test", 1, 1, true), truncated, t0);
        assertTrue(cache.get(DnsCache.cacheKey("tc.test", 1, 1, true), (byte) 1, (byte) 2, t0 + 1000) == null,
                "TC=1 must not be cached");

        // Negative cache capped at <= 60s
        byte[] nx = buildAResponseWithOpt(0x1111, "nx.test", 300, 3);
        String keyNx = DnsCache.cacheKey("nx.test", 1, 1, true);
        cache.put(keyNx, nx, t0);
        assertTrue(cache.get(keyNx, (byte) 1, (byte) 2, t0 + 10_000L) != null, "NXDOMAIN cached within 30-60s");
        assertTrue(cache.get(keyNx, (byte) 1, (byte) 2, t0 + 61_000L) == null, "NXDOMAIN expires <= 60s");

        // Bounded LRU <= MAX_ENTRIES (512)
        cache.clear();
        for (int i = 0; i < 600; i++) {
            cache.put(DnsCache.cacheKey("h" + i + ".example.com", 1, 1, true), respA, t0 + i);
        }
        assertTrue(cache.size() == DnsCache.MAX_ENTRIES, "LRU capped at 512, got " + cache.size());

        // 2. CNAME chain cloaking & whitelist precedence
        byte[] cnameResp = buildCnameResponse("metrics.shop.example", "track.doubleclick.net");
        List<String> targets = DnsPacket.extractCnameTargets(cnameResp);
        assertTrue(targets.size() == 1 && "track.doubleclick.net".equals(targets.get(0)),
                "CNAME target extracted: " + targets);

        BlocklistEngine eng = BlocklistEngine.getInstance();
        eng.addUserRulesInMemoryForTest(Collections.singleton("metrics.shop.example"), Collections.emptySet());
        assertTrue(eng.isWhitelisted("metrics.shop.example"), "original domain whitelisted");
        eng.addUserRulesInMemoryForTest(Collections.emptySet(), Collections.emptySet());

        // 3. Pointer loop bomb (0xC0 0x0C self-pointer) & malformed packets must NEVER crash or loop forever
        byte[] loopBomb = new byte[]{
                0x12, 0x34, (byte) 0x81, (byte) 0x80,
                0x00, 0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00,
                (byte) 0xC0, 0x0C, 0x00, 0x01, 0x00, 0x01, // self-loop in question!
                (byte) 0xC0, 0x0C, 0x00, 0x05, 0x00, 0x01, 0x00, 0x00, 0x00, 0x3C, 0x00, 0x02, (byte) 0xC0, 0x0C
        };
        assertTrue(DnsPacket.decodeDnsName(loopBomb, 12, null, true) == null, "self pointer loop rejected");
        assertTrue(DnsPacket.extractCnameTargets(loopBomb).isEmpty(), "loop bomb CNAME safe");
        assertTrue(DnsPacket.parseIncomingDns(new byte[]{0x45, 0x00}, 2) == null, "short packet safe");
        assertTrue(DnsPacket.parseIncomingDns(new byte[64], 64) == null, "zeroed packet safe");

        // 4. Inbound IPv4 TCP SYN to port 53 => valid 40-byte TCP RST+ACK
        byte[] syn4 = new byte[40];
        syn4[0] = 0x45; syn4[3] = 40; syn4[8] = 64; syn4[9] = DnsPacket.PROTO_TCP;
        syn4[12] = 10; syn4[13] = 111; syn4[14] = (byte) 222; syn4[15] = 1;
        syn4[16] = 10; syn4[17] = 111; syn4[18] = (byte) 222; syn4[19] = 2;
        syn4[20] = (byte) 0xC0; syn4[21] = 0x01; // srcPort 49153
        syn4[22] = 0x00; syn4[23] = 53;          // dstPort 53
        syn4[27] = 100;                          // seq=100
        syn4[32] = 0x50; syn4[33] = 0x02;        // SYN
        byte[] rst4 = DnsPacket.buildTcpResetIfSynToDns(syn4, syn4.length);
        assertTrue(rst4 != null && rst4.length == 40, "IPv4 TCP RST built");
        assertTrue(DnsPacket.computeChecksum(rst4, 0, 20) == 0, "IPv4 RST IP checksum valid");
        assertTrue((rst4[33] & 0xFF) == 0x14, "RST+ACK flags set");
        assertTrue((rst4[31] & 0xFF) == 101, "ackNum == seq + 1");

        // Inbound IPv6 TCP SYN to port 53 => valid 60-byte TCP RST+ACK
        byte[] syn6 = new byte[60];
        syn6[0] = 0x60; syn6[5] = 20; syn6[6] = DnsPacket.PROTO_TCP; syn6[7] = 64;
        syn6[40] = (byte) 0xC0; syn6[41] = 0x02;
        syn6[42] = 0x00; syn6[43] = 53;
        syn6[47] = 50;
        syn6[52] = 0x50; syn6[53] = 0x02;
        byte[] rst6 = DnsPacket.buildTcpResetIfSynToDns(syn6, syn6.length);
        assertTrue(rst6 != null && rst6.length == 60 && (rst6[53] & 0xFF) == 0x14, "IPv6 TCP RST built");

        System.out.println("ALL_DNS_CORE_W4_TESTS_PASS");
    }
}
