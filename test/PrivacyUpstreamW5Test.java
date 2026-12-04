import com.waydefu.adshield.BlocklistEngine;
import com.waydefu.adshield.UpstreamDnsResolver;

import java.io.FileInputStream;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;

/**
 * Pure JVM tests for W5 privacy, encrypted upstream TLS negative cases, and UX settings:
 * - Custom DoT spec parser (IPv4 bootstrap required, rejects hostnames/bad ports)
 * - TLS negative test: untrusted/self-signed cert on loopback server MUST fail closed (return null)
 *   with ZERO silent fallback to plaintext DNS
 * - Category toggles disable matching & bump rulesGeneration for cache invalidation
 * - Optional DoH-bypass guard blocks known public DoH hostnames cleanly
 * - Custom whitelist/blacklist text export & round-trip import with strict domain validation
 * - 3-mode ScopeMode (ALL / EXCLUDE / ONLY) mutual exclusivity
 */
public final class PrivacyUpstreamW5Test {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        String blocklistPath = (args.length > 0) ? args[0] : "res/raw/blocklist.txt";
        BlocklistEngine engine = BlocklistEngine.getInstance();
        try (InputStream is = new FileInputStream(blocklistPath)) {
            engine.loadBuiltInFromStream(is);
        }

        // 1. Custom DoT spec validation
        UpstreamDnsResolver.CustomDotTarget valid = UpstreamDnsResolver.parseCustomDotSpec("9.9.9.9:853#dns.quad9.net");
        assertTrue(valid != null && "9.9.9.9".equals(valid.ip) && valid.port == 853
                && "dns.quad9.net".equals(valid.tlsHostname), "valid custom DoT parsed");
        UpstreamDnsResolver.CustomDotTarget defPort = UpstreamDnsResolver.parseCustomDotSpec("1.1.1.1#cloudflare-dns.com");
        assertTrue(defPort != null && defPort.port == 853, "default port 853 parsed");
        assertTrue(UpstreamDnsResolver.parseCustomDotSpec("dns.quad9.net:853#dns.quad9.net") == null,
                "non-IP bootstrap rejected to prevent VPN DNS loop");
        assertTrue(UpstreamDnsResolver.parseCustomDotSpec("9.9.9.9:99999#dns.quad9.net") == null,
                "invalid port rejected");
        assertTrue(UpstreamDnsResolver.parseCustomDotSpec("9.9.9.9") == null,
                "missing TLS hostname rejected");

        // 2. TLS Negative Test: loopback server presenting non-TLS or unreachable TLS MUST fail closed (null),
        //    NEVER silently falling back to plaintext UDP!
        AtomicInteger udpProtectedCalls = new AtomicInteger(0);
        AtomicInteger tcpProtectedCalls = new AtomicInteger(0);
        UpstreamDnsResolver resolver = new UpstreamDnsResolver(new UpstreamDnsResolver.SocketProtector() {
            @Override
            public boolean protectUdp(java.net.DatagramSocket socket) {
                udpProtectedCalls.incrementAndGet();
                return true;
            }

            @Override
            public boolean protectTcp(Socket socket) {
                tcpProtectedCalls.incrementAndGet();
                return true;
            }
        });

        byte[] dummyQuery = new byte[]{
                0x12, 0x34, 0x01, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0, 0x00, 0x01, 0x00, 0x01
        };

        // 2a. Non-TLS / bad TLS handshake on loopback port => must return null AND never invoke plaintext UDP
        try (ServerSocket fakeServer = new ServerSocket(0)) {
            int port = fakeServer.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket s = fakeServer.accept()) {
                    s.getOutputStream().write("NOT_TLS_GARBAGE".getBytes());
                    s.getOutputStream().flush();
                } catch (Exception ignored) {
                }
            });
            t.setDaemon(true);
            t.start();

            byte[] res = resolver.resolve(
                    UpstreamDnsResolver.Mode.CUSTOM_DOT,
                    "127.0.0.1:" + port + "#dns.google",
                    dummyQuery);
            assertTrue(res == null, "bad TLS must fail closed (return null)");
            assertTrue(tcpProtectedCalls.get() >= 1, "TCP socket protected");
            assertTrue(udpProtectedCalls.get() == 0, "MUST NOT silently fall back to plaintext UDP!");
        }

        // 2b. Real self-signed / untrusted TLS server (generated on the fly via keytool) => MUST reject cert!
        java.io.File tmpDir = java.nio.file.Files.createTempDirectory("adshield-w5-tls").toFile();
        java.io.File ksFile = new java.io.File(tmpDir, "untrusted.jks");
        try {
            Process p = new ProcessBuilder(
                    "keytool", "-genkeypair",
                    "-keystore", ksFile.getAbsolutePath(),
                    "-storepass", "testpass",
                    "-keypass", "testpass",
                    "-alias", "untrusted",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-validity", "1",
                    "-dname", "CN=wrong.example.com")
                    .redirectErrorStream(true)
                    .start();
            assertTrue(p.waitFor() == 0 && ksFile.isFile(), "keytool generated temp untrusted cert");

            java.security.KeyStore ks = java.security.KeyStore.getInstance("JKS");
            try (FileInputStream fis = new FileInputStream(ksFile)) {
                ks.load(fis, "testpass".toCharArray());
            }
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, "testpass".toCharArray());
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(kmf.getKeyManagers(), null, null);
            SSLServerSocketFactory ssf = sc.getServerSocketFactory();
            try (SSLServerSocket sslSrv = (SSLServerSocket) ssf.createServerSocket(0)) {
                int sslPort = sslSrv.getLocalPort();
                Thread t2 = new Thread(() -> {
                    try (Socket s = sslSrv.accept()) {
                        s.getInputStream().read();
                    } catch (Exception ignored) {
                    }
                });
                t2.setDaemon(true);
                t2.start();

                byte[] res2 = resolver.resolve(
                        UpstreamDnsResolver.Mode.CUSTOM_DOT,
                        "127.0.0.1:" + sslPort + "#cloudflare-dns.com",
                        dummyQuery);
                assertTrue(res2 == null, "untrusted/wrong-host TLS cert MUST be rejected");
                assertTrue(udpProtectedCalls.get() == 0, "untrusted cert MUST NOT fall back to plaintext UDP!");
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            ksFile.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
        resolver.closeConnections();

        // 3. Category toggles & cache invalidation generation bump
        long genBefore = engine.getRulesGeneration();
        assertTrue(engine.shouldBlock("api.ad.xiaomi.com"), "system_ad blocked when enabled");
        engine.setCategoryEnabled(null, BlocklistEngine.CAT_SYSTEM_AD, false);
        assertTrue(!engine.shouldBlock("api.ad.xiaomi.com"), "system_ad allowed when category disabled");
        assertTrue(engine.getRulesGeneration() > genBefore, "category toggle bumped rulesGeneration");
        engine.setCategoryEnabled(null, BlocklistEngine.CAT_SYSTEM_AD, true);
        assertTrue(engine.shouldBlock("api.ad.xiaomi.com"), "system_ad blocked again when re-enabled");

        // 4. Optional DoH-bypass guard
        assertTrue(!engine.shouldBlock("dns.google"), "dns.google allowed by default");
        engine.setBlockKnownDoh(null, true);
        BlocklistEngine.MatchResult dohMatch = engine.match("dns.google");
        assertTrue(dohMatch.blocked && "DoH Bypass".equals(dohMatch.provider), "dns.google blocked when DoH guard ON");
        assertTrue(engine.shouldBlock("cloudflare-dns.com"), "cloudflare-dns.com blocked when DoH guard ON");
        engine.setBlockKnownDoh(null, false);

        // 5. Custom list export & round-trip import
        engine.addUserRulesInMemoryForTest(Collections.emptySet(), Collections.emptySet());
        int imported = engine.importUserListsText(null,
                "# comment\nALLOW safe.example.com\nBLOCK evil.ads.test\nBLOCK invalid_no_dot\n");
        assertTrue(imported == 2, "imported 2 valid rules, got " + imported);
        String exported = engine.exportUserListsText();
        assertTrue(exported.contains("ALLOW safe.example.com") && exported.contains("BLOCK evil.ads.test"),
                "export contains both rules");
        engine.addUserRulesInMemoryForTest(Collections.emptySet(), Collections.emptySet());

        // 6. 3-mode scope exclusivity
        Set<String> excl = new HashSet<>();
        excl.add("com.bank.one");
        excl.add("com.bank.two");
        engine.setExcludePackages(null, excl);
        assertTrue(engine.getScopeMode() == BlocklistEngine.ScopeMode.EXCLUDE
                && engine.getExcludedPackagesSnapshot().size() == 2, "EXCLUDE mode set");
        engine.setSingleAppTarget(null, true, "com.target.app");
        assertTrue(engine.getScopeMode() == BlocklistEngine.ScopeMode.ONLY
                && engine.isSingleAppMode(), "ONLY mode set exclusively");
        engine.setSingleAppTarget(null, false, "");
        assertTrue(engine.getScopeMode() == BlocklistEngine.ScopeMode.ALL, "back to ALL mode");

        System.out.println("ALL_PRIVACY_UPSTREAM_W5_TESTS_PASS");
    }
}
