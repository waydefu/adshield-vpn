import com.waydefu.adshield.DnsCache;
import com.waydefu.adshield.DnsPacket;
import com.waydefu.adshield.DnsResolutionCoordinator;
import com.waydefu.adshield.UpstreamDnsResolver;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * Protocol correctness, security, and negative tests for Issue #18 §1 (DNS response security)
 * and §2 (RFC 1035/2181/2308/6891 cache semantics).
 */
public final class DnsSecurityCacheW55Test {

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

    private static byte[] buildQuery(
            int txId, String domain, int qType, int flags2, int flags3,
            boolean withOpt, boolean doBit, int udpSize, byte[] ednsRdata, int ednsVer) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        w16(o, txId);
        o.write(flags2);
        o.write(flags3);
        w16(o, 1);
        w16(o, 0);
        w16(o, 0);
        w16(o, withOpt ? 1 : 0);
        writeName(o, domain);
        w16(o, qType);
        w16(o, 1);
        if (withOpt) {
            o.write(0x00);
            w16(o, DnsPacket.TYPE_OPT);
            w16(o, udpSize);
            o.write(0x00); // extRcode
            o.write(ednsVer & 0xFF);
            w16(o, doBit ? 0x8000 : 0x0000);
            int rdLen = (ednsRdata != null) ? ednsRdata.length : 0;
            w16(o, rdLen);
            if (rdLen > 0) o.write(ednsRdata, 0, rdLen);
        }
        return o.toByteArray();
    }

    private static byte[] buildAResponse(int txId, String domain, int qType, int ttl, int rcode, boolean qr, int opcode) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        w16(o, txId);
        o.write((qr ? 0x80 : 0x00) | ((opcode & 0x0F) << 3) | 0x01);
        o.write(0x80 | (rcode & 0x0F));
        w16(o, 1);
        w16(o, rcode == 0 ? 1 : 0);
        w16(o, 0);
        w16(o, 0);
        writeName(o, domain);
        w16(o, qType);
        w16(o, 1);
        if (rcode == 0) {
            o.write(0xC0); o.write(0x0C);
            w16(o, qType);
            w16(o, 1);
            w32(o, ttl);
            w16(o, 4);
            o.write(93); o.write(184); o.write(216); o.write(34);
        }
        return o.toByteArray();
    }

    private static byte[] buildNegativeWithSoa(int txId, String domain, int rcode, long soaRrTtl, long soaMin) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        w16(o, txId);
        o.write(0x81);
        o.write(0x80 | (rcode & 0x0F));
        w16(o, 1);
        w16(o, 0); // ANCOUNT=0
        w16(o, 1); // NSCOUNT=1 (SOA)
        w16(o, 0);
        writeName(o, domain);
        w16(o, 1);
        w16(o, 1);

        // Authority SOA RR
        writeName(o, "example.com");
        w16(o, DnsPacket.TYPE_SOA);
        w16(o, 1);
        w32(o, soaRrTtl);
        ByteArrayOutputStream rdata = new ByteArrayOutputStream();
        writeName(rdata, "ns1.example.com");
        writeName(rdata, "admin.example.com");
        w32(rdata, 2026120401L); // serial
        w32(rdata, 3600L);       // refresh
        w32(rdata, 600L);        // retry
        w32(rdata, 86400L);      // expire
        w32(rdata, soaMin);      // minimum
        byte[] rd = rdata.toByteArray();
        w16(o, rd.length);
        o.write(rd, 0, rd.length);
        return o.toByteArray();
    }

    private static UpstreamDnsResolver.SocketProtector allowAllProtector(AtomicInteger udpCount, AtomicInteger tcpCount) {
        return new UpstreamDnsResolver.SocketProtector() {
            @Override public boolean protectUdp(DatagramSocket socket) { udpCount.incrementAndGet(); return true; }
            @Override public boolean protectTcp(Socket socket) { tcpCount.incrementAndGet(); return true; }
        };
    }

    private static UpstreamDnsResolver.SocketProtector denyAllProtector() {
        return new UpstreamDnsResolver.SocketProtector() {
            @Override public boolean protectUdp(DatagramSocket socket) { return false; }
            @Override public boolean protectTcp(Socket socket) { return false; }
        };
    }

    private static void testCacheSemantics() {
        DnsCache cache = new DnsCache();
        long t0 = 5_000_000L;

        // 1. TTL=0 MUST NOT be cached
        byte[] qZero = buildQuery(0x1001, "zero.example", 1, 0x01, 0x00, false, false, 0, null, 0);
        byte[] rZero = buildAResponse(0x1001, "zero.example", 1, 0, 0, true, 0);
        String kZero = DnsPacket.extractQueryCacheKey(qZero);
        assertTrue(kZero != null, "valid query key");
        cache.put(kZero, rZero, t0);
        assertTrue(cache.getForQuery(kZero, qZero, t0 + 100L) == null, "TTL=0 must never be cached");

        // 2. Low TTL=2 MUST NOT be stretched (hits at +1s with TTL=1, expires at +2s)
        byte[] qLow = buildQuery(0x1002, "low.example", 1, 0x01, 0x00, false, false, 0, null, 0);
        byte[] rLow = buildAResponse(0x1002, "low.example", 1, 2, 0, true, 0);
        String kLow = DnsPacket.extractQueryCacheKey(qLow);
        cache.put(kLow, rLow, t0);
        byte[] hit1s = cache.getForQuery(kLow, qLow, t0 + 1000L);
        assertTrue(hit1s != null && DnsPacket.extractMinTtlSeconds(hit1s) == 1, "TTL=2 at +1s has TTL=1");
        assertTrue(cache.getForQuery(kLow, qLow, t0 + 2000L) == null, "TTL=2 expires at +2s (never stretched to 5s)");

        // 3. RFC 2308 negative cache: SOA min(rrTtl, minimum), no SOA => no cache, zero minimum => no cache
        byte[] qNeg = buildQuery(0x1003, "missing.example.com", 1, 0x01, 0x00, false, false, 0, null, 0);
        String kNeg = DnsPacket.extractQueryCacheKey(qNeg);
        byte[] nxNoSoa = buildAResponse(0x1003, "missing.example.com", 1, 0, 3, true, 0);
        cache.put(kNeg, nxNoSoa, t0);
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 500L) == null, "NXDOMAIN without SOA must not be cached");

        byte[] nodataNoSoa = buildAResponse(0x1003, "missing.example.com", 1, 0, 0, true, 0);
        nodataNoSoa[7] = 0; // ANCOUNT=0 without actually trimming, make clean NODATA
        byte[] cleanNodata = buildNegativeWithSoa(0x1003, "missing.example.com", 0, 10, 120);
        cache.put(kNeg, cleanNodata, t0);
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 9000L) != null, "NODATA with SOA(10,120) hits at 9s");
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 10_000L) == null, "NODATA with SOA(10,120) expires at 10s");

        byte[] nxSoaMin = buildNegativeWithSoa(0x1003, "missing.example.com", 3, 300, 15);
        cache.put(kNeg, nxSoaMin, t0);
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 14_000L) != null, "NXDOMAIN with SOA(300,15) hits at 14s");
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 15_000L) == null, "NXDOMAIN with SOA(300,15) expires at 15s");

        byte[] nxSoaHigh = buildNegativeWithSoa(0x1003, "missing.example.com", 3, 600, 600);
        cache.put(kNeg, nxSoaHigh, t0);
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 59_000L) != null, "NXDOMAIN capped at 60s hits at 59s");
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 60_000L) == null, "NXDOMAIN capped at 60s expires at 60s");

        byte[] nxSoaZero = buildNegativeWithSoa(0x1003, "missing.example.com", 3, 300, 0);
        cache.put(kNeg, nxSoaZero, t0);
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 100L) == null, "NXDOMAIN with SOA MINIMUM=0 must not be cached");

        // 4. REFUSED / SERVFAIL / malformed must not be cached
        byte[] refused = buildAResponse(0x1003, "missing.example.com", 1, 0, DnsPacket.RCODE_REFUSED, true, 0);
        cache.put(kNeg, refused, t0);
        assertTrue(cache.getForQuery(kNeg, qNeg, t0 + 100L) == null, "REFUSED must not be cached");
        assertTrue(DnsPacket.isErrorRcode(refused), "REFUSED flagged as error RCODE");
        assertTrue(DnsPacket.isErrorRcode(DnsPacket.buildServFailResponse(qNeg)), "SERVFAIL flagged as error RCODE");

        // Truncated RR response (declares ANCOUNT=1 but body cut short) must be rejected by validator & cache
        byte[] truncMalformed = Arrays.copyOf(rLow, rLow.length - 3);
        assertTrue(!DnsPacket.validateResponseMatchesQuery(qLow, truncMalformed), "malformed RR rejected");
        assertTrue(DnsPacket.extractCacheTtlSeconds(truncMalformed) == 0, "malformed RR not cacheable");

        // 5. EDNS / DO / CD / AD isolation & unknown option bypass
        byte[] qPlain = buildQuery(1, "sec.example", 1, 0x01, 0x00, false, false, 0, null, 0);
        byte[] qCd    = buildQuery(2, "sec.example", 1, 0x01, 0x10, false, false, 0, null, 0);
        byte[] qAd    = buildQuery(3, "sec.example", 1, 0x01, 0x20, false, false, 0, null, 0);
        byte[] qEdns0 = buildQuery(4, "sec.example", 1, 0x01, 0x00, true, false, 1232, null, 0);
        byte[] qEdnsDo = buildQuery(5, "sec.example", 1, 0x01, 0x00, true, true, 1232, null, 0);
        byte[] qEdnsEcs = buildQuery(6, "sec.example", 1, 0x01, 0x00, true, false, 1232, new byte[]{0, 8, 0, 4, 0, 1, 24, 0}, 0);
        byte[] qEdnsVer1 = buildQuery(7, "sec.example", 1, 0x01, 0x00, true, false, 1232, null, 1);

        String kPlain = DnsPacket.extractQueryCacheKey(qPlain);
        String kCd = DnsPacket.extractQueryCacheKey(qCd);
        String kAd = DnsPacket.extractQueryCacheKey(qAd);
        String kEdns0 = DnsPacket.extractQueryCacheKey(qEdns0);
        String kEdnsDo = DnsPacket.extractQueryCacheKey(qEdnsDo);
        assertTrue(!kPlain.equals(kCd), "CD=1 isolated from CD=0");
        assertTrue(!kPlain.equals(kAd), "AD=1 isolated from AD=0");
        assertTrue(!kPlain.equals(kEdns0), "EDNS isolated from non-EDNS");
        assertTrue(!kEdns0.equals(kEdnsDo), "DO=1 isolated from DO=0");
        assertTrue(DnsPacket.extractQueryCacheKey(qEdnsEcs) == null, "EDNS with options (ECS) bypasses cache/coalesce");
        assertTrue(DnsPacket.extractQueryCacheKey(qEdnsVer1) == null, "EDNS version != 0 bypasses cache/coalesce");

        // 6. DNS 0x20 mixed-case preservation on cache hit
        byte[] qLower = buildQuery(0x2222, "mixed.example.com", 1, 0x01, 0x00, false, false, 0, null, 0);
        byte[] rLower = buildAResponse(0x2222, "mixed.example.com", 1, 60, 0, true, 0);
        byte[] qMixed = buildQuery(0x3333, "MiXeD.ExAmPlE.CoM", 1, 0x01, 0x00, false, false, 0, null, 0);
        String kLower = DnsPacket.extractQueryCacheKey(qLower);
        String kMixed = DnsPacket.extractQueryCacheKey(qMixed);
        assertTrue(kLower.equals(kMixed), "case-insensitive cache key match");
        cache.put(kLower, rLower, t0);
        byte[] hitMixed = cache.getForQuery(kMixed, qMixed, t0 + 1000L);
        assertTrue(hitMixed != null, "mixed case cache hit");
        assertTrue(DnsPacket.validateResponseMatchesQuery(qMixed, hitMixed), "rewritten response matches mixed query");
        // Verify exact wire bytes of Question QNAME match qMixed
        byte[] expectedQ = Arrays.copyOfRange(qMixed, 12, qMixed.length);
        byte[] actualQ = Arrays.copyOfRange(hitMixed, 12, 12 + expectedQ.length);
        assertTrue(Arrays.equals(expectedQ, actualQ), "0x20 original QNAME wire casing preserved");
    }

    private static void testUdpAndTcpSecurity() throws Exception {
        byte[] query = buildQuery(0x4242, "api.example.com", 1, 0x01, 0x00, false, false, 0, null, 0);
        byte[] goodResp = buildAResponse(0x4242, "api.example.com", 1, 60, 0, true, 0);
        byte[] badTxid = buildAResponse(0x9999, "api.example.com", 1, 60, 0, true, 0);
        byte[] badQr = buildAResponse(0x4242, "api.example.com", 1, 60, 0, false, 0);
        byte[] badQname = buildAResponse(0x4242, "evil.example.com", 1, 60, 0, true, 0);
        byte[] badQtype = buildAResponse(0x4242, "api.example.com", 28, 60, 0, true, 0);
        byte[] badOpcode = buildAResponse(0x4242, "api.example.com", 1, 60, 0, true, 2);

        // Unit check shared validator
        assertTrue(DnsPacket.validateResponseMatchesQuery(query, goodResp), "goodResp validates");
        assertTrue(!DnsPacket.validateResponseMatchesQuery(query, badTxid), "wrong TXID rejected");
        assertTrue(!DnsPacket.validateResponseMatchesQuery(query, badQr), "QR=0 rejected");
        assertTrue(!DnsPacket.validateResponseMatchesQuery(query, badQname), "wrong QNAME rejected");
        assertTrue(!DnsPacket.validateResponseMatchesQuery(query, badQtype), "wrong QTYPE rejected");
        assertTrue(!DnsPacket.validateResponseMatchesQuery(query, badOpcode), "wrong Opcode rejected");

        // UDP protect() failure MUST NOT send any packet
        try (DatagramSocket srv = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            srv.setSoTimeout(300);
            UpstreamDnsResolver denyResolver = new UpstreamDnsResolver(denyAllProtector());
            assertTrue(denyResolver.queryPlainUdp("127.0.0.1", srv.getLocalPort(), query) == null,
                    "UDP protect() failure returns null");
            boolean receivedUnexpected = false;
            try {
                srv.receive(new DatagramPacket(new byte[256], 256));
                receivedUnexpected = true;
            } catch (java.net.SocketTimeoutException expected) {
            }
            assertTrue(!receivedUnexpected, "UDP protect() failure must NOT transmit any packet");
        }

        // UDP spoofed source + bad TXID/QNAME/QR discarded until valid response from expected peer arrives
        AtomicInteger udpCalls = new AtomicInteger();
        AtomicInteger tcpCalls = new AtomicInteger();
        UpstreamDnsResolver resolver = new UpstreamDnsResolver(allowAllProtector(udpCalls, tcpCalls));
        try (DatagramSocket legitSrv = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
             DatagramSocket spoofSrv = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            int port = legitSrv.getLocalPort();
            Thread t = new Thread(() -> {
                try {
                    DatagramPacket in = new DatagramPacket(new byte[512], 512);
                    legitSrv.receive(in);
                    // 1. Spoofed source sends a "valid" response from another port -> kernel connected UDP drops it
                    spoofSrv.send(new DatagramPacket(goodResp, goodResp.length, in.getAddress(), in.getPort()));
                    // 2. Legit source sends wrong TXID, then wrong QNAME, then valid response
                    legitSrv.send(new DatagramPacket(badTxid, badTxid.length, in.getAddress(), in.getPort()));
                    legitSrv.send(new DatagramPacket(badQname, badQname.length, in.getAddress(), in.getPort()));
                    legitSrv.send(new DatagramPacket(goodResp, goodResp.length, in.getAddress(), in.getPort()));
                } catch (Exception ignored) {
                }
            });
            t.setDaemon(true);
            t.start();
            byte[] got = resolver.queryPlainUdp("127.0.0.1", port, query);
            assertTrue(got != null && Arrays.equals(got, goodResp), "UDP rejects spoof/bad packets and accepts valid one");
        }

        // TCP protect() failure MUST NOT connect
        try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            AtomicBoolean accepted = new AtomicBoolean(false);
            Thread t = new Thread(() -> {
                try (Socket s = ss.accept()) { accepted.set(true); } catch (Exception ignored) {}
            });
            t.setDaemon(true);
            t.start();
            UpstreamDnsResolver denyResolver = new UpstreamDnsResolver(denyAllProtector());
            assertTrue(denyResolver.queryPlainTcp("127.0.0.1", ss.getLocalPort(), query) == null,
                    "TCP protect() failure returns null");
            t.join(250);
            assertTrue(!accepted.get(), "TCP protect() failure must NOT open connection");
        }

        // TCP negative response validation (wrong QNAME rejected, valid response accepted)
        try (ServerSocket ss = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread t = new Thread(() -> {
                for (byte[] reply : new byte[][]{badQname, goodResp}) {
                    try (Socket s = ss.accept()) {
                        DataInputStream in = new DataInputStream(s.getInputStream());
                        int len = in.readUnsignedShort();
                        in.readFully(new byte[len]);
                        DataOutputStream out = new DataOutputStream(s.getOutputStream());
                        out.writeShort(reply.length);
                        out.write(reply);
                        out.flush();
                    } catch (Exception ignored) {
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            assertTrue(resolver.queryPlainTcp("127.0.0.1", port, query) == null, "TCP rejects wrong QNAME response");
            byte[] tcpOk = resolver.queryPlainTcp("127.0.0.1", port, query);
            assertTrue(tcpOk != null && Arrays.equals(tcpOk, goodResp), "TCP accepts valid response");
        }
    }

    private static void testDotAndDohSecurity() throws Exception {
        byte[] query = buildQuery(0x7777, "secure.example.com", 1, 0x01, 0x00, false, false, 0, null, 0);
        byte[] goodResp = buildAResponse(0x7777, "secure.example.com", 1, 120, 0, true, 0);
        byte[] badTxid = buildAResponse(0x8888, "secure.example.com", 1, 120, 0, true, 0);

        File tmpDir = java.nio.file.Files.createTempDirectory("adshield-w55-tls").toFile();
        File ksFile = new File(tmpDir, "loopback.jks");
        try {
            Process p = new ProcessBuilder(
                    "keytool", "-genkeypair",
                    "-keystore", ksFile.getAbsolutePath(),
                    "-storepass", "testpass",
                    "-keypass", "testpass",
                    "-alias", "loopback",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-validity", "1",
                    "-dname", "CN=dns.localtest",
                    "-ext", "SAN=DNS:dns.localtest")
                    .redirectErrorStream(true)
                    .start();
            assertTrue(p.waitFor() == 0 && ksFile.isFile(), "keytool created loopback SAN cert");

            KeyStore ks = KeyStore.getInstance("JKS");
            try (FileInputStream fis = new FileInputStream(ksFile)) {
                ks.load(fis, "testpass".toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "testpass".toCharArray());
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);

            SSLContext serverCtx = SSLContext.getInstance("TLS");
            serverCtx.init(kmf.getKeyManagers(), null, null);
            SSLContext clientTrustCtx = SSLContext.getInstance("TLS");
            clientTrustCtx.init(null, tmf.getTrustManagers(), null);
            SSLSocketFactory trustingFactory = clientTrustCtx.getSocketFactory();

            AtomicInteger udpCalls = new AtomicInteger();
            AtomicInteger tcpCalls = new AtomicInteger();
            UpstreamDnsResolver trustedResolver = new UpstreamDnsResolver(
                    allowAllProtector(udpCalls, tcpCalls), trustingFactory);
            UpstreamDnsResolver defaultResolver = new UpstreamDnsResolver(
                    allowAllProtector(udpCalls, tcpCalls));
            UpstreamDnsResolver denyResolver = new UpstreamDnsResolver(denyAllProtector(), trustingFactory);

            // 1. DoT: protectTcp=false fails closed, wrong TXID rejected, valid response accepted, hostname mismatch fails
            SSLServerSocketFactory ssf = serverCtx.getServerSocketFactory();
            try (SSLServerSocket dotSrv = (SSLServerSocket) ssf.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                int dotPort = dotSrv.getLocalPort();
                Thread t = new Thread(() -> {
                    for (byte[] reply : new byte[][]{badTxid, goodResp}) {
                        try (Socket s = dotSrv.accept()) {
                            DataInputStream in = new DataInputStream(s.getInputStream());
                            int len = in.readUnsignedShort();
                            in.readFully(new byte[len]);
                            DataOutputStream out = new DataOutputStream(s.getOutputStream());
                            out.writeShort(reply.length);
                            out.write(reply);
                            out.flush();
                        } catch (Exception ignored) {
                        }
                    }
                    // Third connection for wrong-hostname / untrusted check
                    try (Socket s = dotSrv.accept()) {
                        s.getInputStream().read();
                    } catch (Exception ignored) {
                    }
                });
                t.setDaemon(true);
                t.start();

                assertTrue(denyResolver.queryDot("127.0.0.1", dotPort, "dns.localtest", query) == null,
                        "DoT protectTcp=false fails closed");
                assertTrue(trustedResolver.queryDot("127.0.0.1", dotPort, "dns.localtest", query) == null,
                        "DoT rejects wrong TXID response");
                byte[] dotOk = trustedResolver.queryDot("127.0.0.1", dotPort, "dns.localtest", query);
                assertTrue(dotOk != null && Arrays.equals(dotOk, goodResp), "DoT accepts valid response");
                assertTrue(trustedResolver.queryDot("127.0.0.1", dotPort, "wrong.host", query) == null,
                        "DoT rejects wrong TLS hostname");
                assertTrue(udpCalls.get() == 0, "DoT never falls back to plaintext UDP");
                trustedResolver.closeConnections();
            }

            // 2. DoH: protectTcp=false, untrusted cert, HTTP 500, wrong Content-Type, bad DNS TXID, valid chunked 200
            try (SSLServerSocket dohSrv = (SSLServerSocket) ssf.createServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))) {
                int dohPort = dohSrv.getLocalPort();
                String[] rawResponses = new String[]{
                        "HTTP/1.1 500 Internal Server Error\r\nContent-Type: application/dns-message\r\nContent-Length: 0\r\n\r\n",
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: " + goodResp.length + "\r\n\r\n",
                        "HTTP/1.1 200 OK\r\nContent-Type: application/dns-message\r\nContent-Length: " + badTxid.length + "\r\n\r\n",
                        "HTTP/1.1 200 OK\r\nContent-Type: application/dns-message; charset=binary\r\nTransfer-Encoding: chunked\r\n\r\n"
                };
                Thread t = new Thread(() -> {
                    for (int i = 0; i < rawResponses.length; i++) {
                        try (Socket s = dohSrv.accept()) {
                            drainHttpRequest(s.getInputStream());
                            OutputStream out = s.getOutputStream();
                            out.write(rawResponses[i].getBytes(StandardCharsets.US_ASCII));
                            if (i == 1) out.write(goodResp);
                            else if (i == 2) out.write(badTxid);
                            else if (i == 3) {
                                String hex = Integer.toHexString(goodResp.length) + "\r\n";
                                out.write(hex.getBytes(StandardCharsets.US_ASCII));
                                out.write(goodResp);
                                out.write("\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                            }
                            out.flush();
                        } catch (Exception ignored) {
                        }
                    }
                    // Extra accept for untrusted default-truststore test
                    try (Socket s = dohSrv.accept()) {
                        s.getInputStream().read();
                    } catch (Exception ignored) {
                    }
                });
                t.setDaemon(true);
                t.start();

                assertTrue(denyResolver.queryDoh("127.0.0.1", dohPort, "/dns-query", "dns.localtest", query) == null,
                        "DoH protectTcp=false fails closed without connecting");
                assertTrue(trustedResolver.queryDoh("127.0.0.1", dohPort, "/dns-query", "dns.localtest", query) == null,
                        "DoH rejects HTTP 500");
                assertTrue(trustedResolver.queryDoh("127.0.0.1", dohPort, "/dns-query", "dns.localtest", query) == null,
                        "DoH rejects non-dns-message Content-Type");
                assertTrue(trustedResolver.queryDoh("127.0.0.1", dohPort, "/dns-query", "dns.localtest", query) == null,
                        "DoH rejects bad DNS TXID inside HTTP 200");
                byte[] dohOk = trustedResolver.queryDoh("127.0.0.1", dohPort, "/dns-query", "dns.localtest", query);
                assertTrue(dohOk != null && Arrays.equals(dohOk, goodResp),
                        "DoH accepts valid chunked HTTP 200 application/dns-message");
                assertTrue(defaultResolver.queryDoh("127.0.0.1", dohPort, "/dns-query", "dns.localtest", query) == null,
                        "DoH rejects untrusted TLS cert under platform default truststore");
                assertTrue(udpCalls.get() == 0, "DoH never falls back to plaintext UDP");
            }
            try (ServerSocket handshake = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
                 SSLServerSocket exchange = (SSLServerSocket) ssf.createServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
                testDotCancellation(handshake, trustingFactory, query, goodResp, true);
                testDotCancellation(exchange, trustingFactory, query, goodResp, false);
            }
            measureTransport(ssf, trustingFactory, false);
            measureTransport(ssf, trustingFactory, true);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            ksFile.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    private static Thread start(Runnable task) {
        Thread thread = new Thread(task);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static void testDotCancellation(ServerSocket server, SSLSocketFactory trust, byte[] query,
                                            byte[] reply, boolean handshake) throws Exception {
        AtomicInteger udp = new AtomicInteger();
        AtomicInteger tcp = new AtomicInteger();
        UpstreamDnsResolver resolver = new UpstreamDnsResolver(allowAllProtector(udp, tcp), trust);
        DnsResolutionCoordinator coordinator = new DnsResolutionCoordinator(new DnsCache(), () -> false,
                domain -> null, domain -> false, request -> null, resolver::closeConnections,
                System::currentTimeMillis, 4400);
        String ip = server.getInetAddress().getHostAddress();
        int port = server.getLocalPort();
        CountDownLatch ioBlocked = new CountDownLatch(1);
        server.setSoTimeout(5000);
        FutureTask<Void> peer = new FutureTask<>(() -> {
            try (Socket s = server.accept()) {
                s.setSoTimeout(5000);
                DataInputStream in = new DataInputStream(s.getInputStream());
                if (handshake) {
                    assertTrue(in.read() == 22, "client sent a TLS handshake record");
                } else {
                    assertTrue(Arrays.equals(readDotQuery(in), query), "peer reached the response-read boundary");
                }
                ioBlocked.countDown();
                while (in.read() != -1) { /* Drain the handshake record before TCP EOF. */ }
            }
            if (!handshake) {
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(s.getInputStream());
                    for (int i = 0; i < 2; i++) {
                        assertTrue(Arrays.equals(readDotQuery(in), query), "fresh or reused DoT framing");
                        sendDotReply(s, reply);
                    }
                }
            }
            return null;
        });
        start(peer);
        FutureTask<byte[]> first = new FutureTask<>(() -> resolver.queryDot(ip, port, "dns.localtest", query));
        start(first);
        assertTrue(ioBlocked.await(5, TimeUnit.SECONDS), "DoT is blocked in actual socket I/O");
        FutureTask<byte[]> queued = new FutureTask<>(() -> resolver.queryDot(ip, port, "dns.localtest", query));
        Thread waiter = start(queued);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (waiter.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1);
        assertTrue(waiter.getState() == Thread.State.BLOCKED, "second exchange is queued behind framing lock");
        FutureTask<Void> invalidate = new FutureTask<>(() -> {
            if (handshake) coordinator.closeSession();
            else coordinator.invalidate(true);
            return null;
        });
        start(invalidate);
        invalidate.get(1, TimeUnit.SECONDS);
        assertTrue(first.get(1, TimeUnit.SECONDS) == null && queued.get(1, TimeUnit.SECONDS) == null,
                "both old DoT exchanges cancelled before timeout");
        assertTrue(tcp.get() == 1 && udp.get() == 0, "cancellation never retries stale work or downgrades");
        if (!handshake) {
            assertTrue(Arrays.equals(resolver.queryDot(ip, port, "dns.localtest", query), reply), "new generation succeeds");
            assertTrue(Arrays.equals(resolver.queryDot(ip, port, "dns.localtest", query), reply), "new connection is reusable");
            assertTrue(tcp.get() == 2, "only one fresh connection");
        }
        resolver.closeConnections();
        peer.get(5, TimeUnit.SECONDS);
    }

    private static byte[] readDotQuery(DataInputStream in) throws Exception {
        byte[] message = new byte[in.readUnsignedShort()];
        in.readFully(message);
        return message;
    }

    private static void sendDotReply(Socket socket, byte[] reply) throws Exception {
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeShort(reply.length);
        out.write(reply);
        out.flush();
    }

    private static void measureTransport(SSLServerSocketFactory factory, SSLSocketFactory trust,
                                         boolean doh) throws Exception {
        final int size = 24;
        byte[][] queries = new byte[size][];
        byte[][] responses = new byte[size][];
        for (int i = 0; i < size; i++) {
            String domain = "corpus-" + i + ".example.com";
            queries[i] = buildQuery(0x0100 + i, domain, 1, 0x01, 0x00, false, false, 0, null, 0);
            responses[i] = buildAResponse(0x0100 + i, domain, 1, 120, 0, true, 0);
        }
        AtomicInteger handshakes = new AtomicInteger();
        try (SSLServerSocket server = (SSLServerSocket) factory.createServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            server.setSoTimeout(5000);
            FutureTask<Void> peer = new FutureTask<>(() -> {
                for (int i = 0; i < (doh ? size : 1); i++) {
                    try (javax.net.ssl.SSLSocket socket = (javax.net.ssl.SSLSocket) server.accept()) {
                        socket.setSoTimeout(5000);
                        socket.setTcpNoDelay(true);
                        socket.startHandshake();
                        handshakes.incrementAndGet();
                        if (doh) {
                            drainHttpRequest(socket.getInputStream());
                            OutputStream out = socket.getOutputStream();
                            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/dns-message\r\n"
                                    + "Content-Length: " + responses[i].length + "\r\nConnection: close\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                            out.write(responses[i]);
                            out.flush();
                        } else {
                            DataInputStream in = new DataInputStream(socket.getInputStream());
                            for (int n = 0; n < size; n++) {
                                assertTrue(Arrays.equals(readDotQuery(in), queries[n]), "same DoT corpus");
                                sendDotReply(socket, responses[n]);
                            }
                        }
                    }
                }
                return null;
            });
            start(peer);
            int port = server.getLocalPort();
            String ip = server.getInetAddress().getHostAddress();
            UpstreamDnsResolver resolver = new UpstreamDnsResolver(null, trust);
            DnsResolutionCoordinator coordinator = new DnsResolutionCoordinator(new DnsCache(), () -> false,
                    domain -> null, domain -> false, request -> doh
                            ? resolver.queryDoh(ip, port, "/dns-query", "dns.localtest", request)
                            : resolver.queryDot(ip, port, "dns.localtest", request), resolver::closeConnections,
                    System::currentTimeMillis, 4400);
            try {
                for (boolean warm : new boolean[]{false, true}) {
                    long[] nanos = new long[size];
                    int before = handshakes.get();
                    for (int i = 0; i < size; i++) {
                        String key = DnsPacket.extractQueryCacheKey(queries[i]);
                        long start = System.nanoTime();
                        DnsResolutionCoordinator.Decision result = warm
                                ? coordinator.tryFastPath(queries[i], null, key)
                                : coordinator.resolveUpstream(queries[i], null, key);
                        nanos[i] = System.nanoTime() - start;
                        assertTrue(result != null && result.cacheHit == warm
                                && DnsPacket.validateResponseMatchesQuery(queries[i], result.dnsResponse),
                                "expected valid cold lookup or warm cache hit");
                    }
                    if (!warm) {
                        resolver.closeConnections();
                        peer.get(5, TimeUnit.SECONDS);
                    }
                    int tls = handshakes.get() - before;
                    assertTrue(tls == (warm ? 0 : doh ? size : 1), "expected TLS handshake count");
                    Arrays.sort(nanos);
                    System.out.printf(java.util.Locale.ROOT, "DOH_DOT_LOOPBACK %s %s n=%d tls=%d p50=%.3fms p95=%.3fms p99=%.3fms%n",
                            doh ? "DoH" : "DoT", warm ? "warm" : "cold", size, tls,
                            percentileMs(nanos, 0.50), percentileMs(nanos, 0.95), percentileMs(nanos, 0.99));
                }
            } finally {
                resolver.closeConnections();
            }
        }
    }

    private static double percentileMs(long[] samples, double percentile) {
        return samples[(int) Math.ceil(samples.length * percentile) - 1] / 1_000_000.0;
    }

    private static void drainHttpRequest(InputStream rawIn) throws Exception {
        BufferedInputStream in = new BufferedInputStream(rawIn);
        ByteArrayOutputStream headers = new ByteArrayOutputStream();
        int b, state = 0;
        while ((b = in.read()) != -1) {
            headers.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = 0;
        }
        String hdr = headers.toString(StandardCharsets.US_ASCII.name());
        int contentLen = 0;
        for (String line : hdr.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                contentLen = Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        byte[] body = new byte[contentLen];
        int off = 0;
        while (off < contentLen) {
            int n = in.read(body, off, contentLen - off);
            if (n < 0) break;
            off += n;
        }
    }

    public static void main(String[] args) throws Exception {
        testCacheSemantics();
        testUdpAndTcpSecurity();
        testDotAndDohSecurity();
        System.out.println("ALL_DNS_SECURITY_CACHE_W55_TESTS_PASS");
    }
}
