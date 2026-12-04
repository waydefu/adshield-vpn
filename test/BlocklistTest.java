import com.waydefu.adshield.BlocklistEngine;
import com.waydefu.adshield.VpnStateStore;

import java.io.FileInputStream;
import java.io.InputStream;

/**
 * Pure JVM unit tests for BlocklistEngine normalization, suffix matching, safe-domain guards,
 * and VpnStateStore rate formatting.
 */
public final class BlocklistTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        String blocklistPath = (args.length > 0) ? args[0] : "res/raw/blocklist.txt";
        BlocklistEngine engine = BlocklistEngine.getInstance();
        try (InputStream is = new FileInputStream(blocklistPath)) {
            engine.loadBuiltInFromStream(is);
        }

        assertTrue(engine.getBuiltInRuleCount() >= 240,
                "Expected >= 240 built-in rules, got " + engine.getBuiltInRuleCount());

        // Block rate formatting checks
        assertTrue("0%".equals(VpnStateStore.formatBlockRate(0, 0)), "0/0 => 0%");
        assertTrue("0%".equals(VpnStateStore.formatBlockRate(0, 50)), "0/50 => 0%");
        assertTrue("2.5%".equals(VpnStateStore.formatBlockRate(1, 39)), "1/40 => 2.5%");
        assertTrue("25%".equals(VpnStateStore.formatBlockRate(25, 75)), "25/100 => 25%");

        // Normalization checks
        assertTrue("doubleclick.net".equals(BlocklistEngine.normalizeDomain("  0.0.0.0 DOUBLECLICK.NET.  ")),
                "hosts format normalization");
        assertTrue("ads.example.com".equals(BlocklistEngine.normalizeDomain("https://ads.example.com/path")),
                "URL format normalization");

        // Must block (exact + deep subdomain suffix matching)
        String[] mustBlock = new String[]{
                "googleads.g.doubleclick.net",
                "pagead2.googlesyndication.com",
                "ep1.adtrafficquality.google",
                "adservice.google.com",
                "adservice.google.com.tw",
                "d.applovin.com",
                "adserver.unityads.unity3d.com",
                "ads.api.vungle.com",
                "api.ad.xiaomi.com",
                "tracking.intl.miui.com",
                "core.airbridge.io",
                "ad.tenmax.io",
                "api.dable.io"
        };
        for (String d : mustBlock) {
            assertTrue(engine.shouldBlock(d), "Expected BLOCKED: " + d);
        }

        // Must NOT block (core auth, CDN, deep links, normal web)
        String[] mustAllow = new String[]{
                "google.com",
                "www.google.com",
                "googleapis.com",
                "play.googleapis.com",
                "gstatic.com",
                "graph.facebook.com",
                "api.line.me",
                "github.com",
                "example.com",
                "frontia.ai",
                "frontia.airbridge.io"
        };
        for (String d : mustAllow) {
            assertTrue(!engine.shouldBlock(d), "Unexpected false positive BLOCKED: " + d);
        }

        System.out.println("ALL_BLOCKLIST_TESTS_PASS (" + engine.getBuiltInRuleCount() + " rules)");
    }
}
