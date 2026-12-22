import com.waydefu.adshield.BlocklistEngine;
import com.waydefu.adshield.RuleUpdateManager;
import com.waydefu.adshield.VpnStateStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure JVM unit tests for W1:
 * - Structured rule parsing (id|domain|provider|category|region) & normalization
 * - Most-specific suffix match priority, whitelist override, custom blacklist = Unknown
 * - Anti-false-positive regression (login, CDN, payment, chat, gaming, deep links)
 * - RuleUpdateManager: manifest validation, HTTPS allowlist, SHA-256 mismatch rejection,
 *   malformed/duplicate/oversized rejection, cancellation, atomic hot-swap + listener,
 *   rollback to previous, corrupted-disk fallback on restart, reset to built-in.
 */
public final class BlocklistTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    private static void assertThrows(Runnable r, String msg) {
        try {
            r.run();
        } catch (Throwable expected) {
            return;
        }
        throw new AssertionError("Expected exception: " + msg);
    }

    public static void main(String[] args) throws Exception {
        String blocklistPath = (args.length > 0) ? args[0] : "res/raw/blocklist.txt";
        BlocklistEngine engine = BlocklistEngine.getInstance();
        try (InputStream is = new FileInputStream(blocklistPath)) {
            engine.loadBuiltInFromStream(is);
        }

        assertTrue(engine.getActiveRuleCount() >= 300,
                "Expected >= 300 structured rules, got " + engine.getActiveRuleCount());

        // Block rate formatting checks
        assertTrue("—".equals(VpnStateStore.formatBlockRate(0, 0)), "0/0 => — (no samples)");
        assertTrue("0%".equals(VpnStateStore.formatBlockRate(0, 50)), "0/50 => 0%");
        assertTrue("2.5%".equals(VpnStateStore.formatBlockRate(1, 39)), "1/40 => 2.5%");
        assertTrue("25%".equals(VpnStateStore.formatBlockRate(25, 75)), "25/100 => 25%");

        // Normalization & domain validation
        assertTrue("doubleclick.net".equals(BlocklistEngine.normalizeDomain("  0.0.0.0 DOUBLECLICK.NET.  ")),
                "hosts format normalization");
        assertTrue("ads.example.com".equals(BlocklistEngine.normalizeDomain("https://ads.example.com/path")),
                "URL format normalization");
        assertTrue(!BlocklistEngine.isValidDomain("-bad.com"), "leading hyphen rejected");
        assertTrue(!BlocklistEngine.isValidDomain("singlelabel"), "single label rejected");
        assertTrue(!BlocklistEngine.isValidDomain("bad..domain.com"), "empty label rejected");

        // Structured metadata matching checks
        BlocklistEngine.MatchResult mAdmob = engine.match("googleads.g.doubleclick.net");
        assertTrue(mAdmob.blocked, "AdMob blocked");
        assertTrue("Google AdMob".equals(mAdmob.provider), "AdMob provider: " + mAdmob.provider);
        assertTrue(BlocklistEngine.CAT_AD.equals(mAdmob.category), "AdMob category: " + mAdmob.category);
        assertTrue("doubleclick.net".equals(mAdmob.matchedDomain), "matched parent domain");

        BlocklistEngine.MatchResult mMiui = engine.match("api.ad.xiaomi.com");
        assertTrue(mMiui.blocked && "Xiaomi / HyperOS".equals(mMiui.provider)
                && BlocklistEngine.CAT_SYSTEM_AD.equals(mMiui.category), "HyperOS system_ad match");

        BlocklistEngine.MatchResult mAir = engine.match("core.airbridge.io");
        assertTrue(mAir.blocked && "Airbridge".equals(mAir.provider)
                && BlocklistEngine.CAT_TRACKER.equals(mAir.category), "Airbridge tracker match");

        // Must block curated regional/mobile/web domains
        String[] mustBlock = new String[]{
                "pagead2.googlesyndication.com",
                "ep1.adtrafficquality.google",
                "adservice.google.com.tw",
                "d.applovin.com",
                "adserver.unityads.unity3d.com",
                "ads.api.vungle.com",
                "tracking.intl.miui.com",
                "ad.tenmax.io",
                "api.dable.io",
                "mobads.baidu.com",
                "yads.yahoo.co.jp",
                "ad.kakaocdn.net"
        };
        for (String d : mustBlock) {
            assertTrue(engine.shouldBlock(d), "Expected BLOCKED: " + d);
        }

        // Anti-false-positive regression (login, CDN, payment, chat, gaming, deep links)
        String[] mustAllow = new String[]{
                "google.com", "www.google.com", "accounts.google.com",
                "googleapis.com", "play.googleapis.com", "gstatic.com",
                "graph.facebook.com", "api.line.me", "obs.line-apps.com",
                "kauth.kakao.com", "appleid.apple.com",
                "pay.google.com", "api.stripe.com", "paypal.com", "ecpay.com.tw",
                "github.com", "cdn.cloudflare.net", "cdn.jsdelivr.net",
                "example.com", "frontia.ai", "frontia.airbridge.io",
                "hoyoverse.com", "kurogames.com", "hypergryph.com",
                "dcard.tw", "gamer.com.tw", "discord.com"
        };
        for (String d : mustAllow) {
            assertTrue(!engine.shouldBlock(d), "Unexpected false positive BLOCKED: " + d);
        }

        // Whitelist priority + Custom blacklist NEVER guesses provider (must be Unknown)
        engine.addUserRulesInMemoryForTest(
                Collections.singleton("doubleclick.net"),
                Collections.singleton("custom-ad.example.org"));
        assertTrue(!engine.shouldBlock("googleads.g.doubleclick.net"), "whitelist must override built-in rule");
        BlocklistEngine.MatchResult mCustom = engine.match("sub.custom-ad.example.org");
        assertTrue(mCustom.blocked && mCustom.customRule
                && BlocklistEngine.PROVIDER_UNKNOWN.equals(mCustom.provider)
                && BlocklistEngine.CAT_UNKNOWN.equals(mCustom.category),
                "custom blacklist must use Unknown provider/category");
        engine.addUserRulesInMemoryForTest(Collections.emptySet(), Collections.emptySet());

        // Most-specific suffix priority test
        BlocklistEngine.RuleSnapshot specSnap = BlocklistEngine.parseSnapshot(
                "r-1|example.net|Generic Net|ad|global\nr-2|sub.example.net|Specific Vendor|tracker|tw\n",
                "test-spec", BlocklistEngine.SOURCE_MANUAL_UPDATE, "", true);
        engine.swapActiveSnapshot(specSnap);
        BlocklistEngine.MatchResult mSpec = engine.match("a.sub.example.net");
        assertTrue(mSpec.blocked && "r-2".equals(mSpec.ruleId) && "Specific Vendor".equals(mSpec.provider),
                "most-specific suffix rule must win, got " + mSpec.ruleId);

        // RuleUpdateManager tests (manifest, HTTPS allowlist, SHA-256, cancel, hot-swap, rollback, corruption)
        assertTrue(RuleUpdateManager.isTrustedHttpsUrl(RuleUpdateManager.DEFAULT_MANIFEST_URL), "default manifest trusted");
        assertTrue(!RuleUpdateManager.isTrustedHttpsUrl("http://raw.githubusercontent.com/waydefu/adshield-vpn/main/rules/manifest.json"),
                "plain http rejected");
        assertTrue(!RuleUpdateManager.isTrustedHttpsUrl("https://evil.example.com/waydefu/adshield-vpn/rules.txt"),
                "untrusted host rejected");
        assertTrue(!RuleUpdateManager.isTrustedHttpsUrl("https://raw.githubusercontent.com/other/repo/main/rules.txt"),
                "untrusted repo path rejected");
        assertTrue(!RuleUpdateManager.isTrustedHttpsUrl("https://raw.githubusercontent.com/waydefu/adshield-vpn/../other/rules.txt"),
                "path traversal rejected");

        // Cancel token immediately aborts fetch
        RuleUpdateManager.CancelToken cancelled = new RuleUpdateManager.CancelToken();
        cancelled.cancel();
        assertThrows(() -> {
            try {
                RuleUpdateManager.fetchManifest(RuleUpdateManager.DEFAULT_MANIFEST_URL, cancelled);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, "cancelled fetch must fail cleanly");

        // Manifest + atomic update + cache-invalidation hook + rollback + corruption fallback
        File tmpDir = Files.createTempDirectory("adshield-w1-test").toFile();
        try {
            AtomicInteger invalidations = new AtomicInteger(0);
            Runnable listener = invalidations::incrementAndGet;
            engine.addRulesChangedListener(listener);

            String rulesV1 = "ad-1|v1-ad.example.com|VendorOne|ad|global\n";
            byte[] bytesV1 = rulesV1.getBytes(StandardCharsets.UTF_8);
            String shaV1 = RuleUpdateManager.sha256Hex(bytesV1);
            String jsonV1 = "{\"formatVersion\":1,\"version\":\"2026.12.04-v1\",\"ruleCount\":1,\"added\":1,\"removed\":0,"
                    + "\"sizeBytes\":" + bytesV1.length + ",\"sha256\":\"" + shaV1
                    + "\",\"url\":\"https://raw.githubusercontent.com/waydefu/adshield-vpn/main/rules/rules.txt\",\"notes\":\"v1\"}";
            RuleUpdateManager.Manifest mV1 = RuleUpdateManager.parseManifest(jsonV1);
            RuleUpdateManager.applyValidatedRules(tmpDir, bytesV1, mV1);
            assertTrue(engine.shouldBlock("x.v1-ad.example.com"), "v1 applied live");
            assertTrue(invalidations.get() >= 1, "rulesChangedListener invoked on swap");

            // Bad SHA-256 must be rejected without touching active rules
            String badJson = jsonV1.replace(shaV1, "0000000000000000000000000000000000000000000000000000000000000000");
            RuleUpdateManager.Manifest mBadSha = RuleUpdateManager.parseManifest(badJson);
            assertThrows(() -> {
                try {
                    RuleUpdateManager.applyValidatedRules(tmpDir, bytesV1, mBadSha);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "SHA-256 mismatch rejected");
            assertTrue(engine.shouldBlock("x.v1-ad.example.com"), "v1 still active after bad sha");

            // Duplicate domain in strict update rejected
            String dupRules = "ad-1|dup.example.com|V|ad|global\nad-2|dup.example.com|V|ad|global\n";
            byte[] dupBytes = dupRules.getBytes(StandardCharsets.UTF_8);
            String dupSha = RuleUpdateManager.sha256Hex(dupBytes);
            RuleUpdateManager.Manifest mDup = new RuleUpdateManager.Manifest(
                    1, "bad-dup", 2, 2, 0, dupBytes.length, dupSha,
                    "https://raw.githubusercontent.com/waydefu/adshield-vpn/main/rules/rules.txt", "");
            assertThrows(() -> {
                try {
                    RuleUpdateManager.applyValidatedRules(tmpDir, dupBytes, mDup);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "duplicate domain rejected");

            // Apply v2 => v1 becomes previous backup
            String rulesV2 = "ad-1|v2-ad.example.com|VendorTwo|tracker|tw\n";
            byte[] bytesV2 = rulesV2.getBytes(StandardCharsets.UTF_8);
            String shaV2 = RuleUpdateManager.sha256Hex(bytesV2);
            RuleUpdateManager.Manifest mV2 = new RuleUpdateManager.Manifest(
                    1, "2026.12.04-v2", 1, 1, 1, bytesV2.length, shaV2,
                    "https://raw.githubusercontent.com/waydefu/adshield-vpn/main/rules/rules.txt", "v2");
            RuleUpdateManager.applyValidatedRules(tmpDir, bytesV2, mV2);
            assertTrue(engine.shouldBlock("v2-ad.example.com") && !engine.shouldBlock("v1-ad.example.com"), "v2 active");
            assertTrue(RuleUpdateManager.hasPreviousSnapshot(tmpDir), "previous snapshot saved");

            // Simulate restart persistence
            BlocklistEngine.RuleSnapshot reloaded = RuleUpdateManager.loadPersistedSnapshotOrNull(tmpDir);
            assertTrue(reloaded != null && "2026.12.04-v2".equals(reloaded.version), "v2 persisted across restart");

            // Corrupt active_snapshot.txt => boot loader falls back cleanly to previous (v1)
            try (FileOutputStream fos = new FileOutputStream(new File(new File(tmpDir, "rules_store"), "active_snapshot.txt"))) {
                fos.write("CORRUPTED!!!".getBytes(StandardCharsets.UTF_8));
            }
            BlocklistEngine.RuleSnapshot fallback = RuleUpdateManager.loadPersistedSnapshotOrNull(tmpDir);
            assertTrue(fallback != null && "2026.12.04-v1".equals(fallback.version),
                    "corrupted active falls back to previous v1");

            // Explicit rollback to previous (v1)
            RuleUpdateManager.rollbackToPrevious(tmpDir);
            assertTrue(engine.shouldBlock("v1-ad.example.com") && !engine.shouldBlock("v2-ad.example.com"),
                    "rollback restored v1");

            // Reset to built-in offline ruleset
            RuleUpdateManager.resetToBuiltIn(tmpDir);
            assertTrue(BlocklistEngine.SOURCE_BUILTIN.equals(engine.getActiveSnapshot().source),
                    "reset restored built-in");
            assertTrue(engine.shouldBlock("googleads.g.doubleclick.net"), "built-in active after reset");

            engine.removeRulesChangedListener(listener);
        } finally {
            deleteRecursive(tmpDir);
        }

        // Also validate repo rules/manifest.json if present
        File repoManifest = new File("rules/manifest.json");
        if (repoManifest.isFile()) {
            String mJson = new String(Files.readAllBytes(repoManifest.toPath()), StandardCharsets.UTF_8);
            RuleUpdateManager.Manifest m = RuleUpdateManager.parseManifest(mJson);
            byte[] repoRules = Files.readAllBytes(new File("rules/rules.txt").toPath());
            assertTrue(m.sha256.equals(RuleUpdateManager.sha256Hex(repoRules)), "repo manifest sha256 matches rules.txt");
            assertTrue(m.sizeBytes == repoRules.length, "repo manifest sizeBytes matches rules.txt");
            assertTrue(m.ruleCount == engine.getBuiltInSnapshot().size(), "repo manifest ruleCount matches built-in");
        }

        System.out.println("ALL_BLOCKLIST_TESTS_PASS (" + engine.getActiveRuleCount() + " rules + W1 update/rollback)");
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
