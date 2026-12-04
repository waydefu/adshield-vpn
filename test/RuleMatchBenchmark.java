import com.waydefu.adshield.BlocklistEngine;

import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;

/**
 * Reproducible JVM micro-benchmark for BlocklistEngine.shouldBlock() matching latency.
 * Measures P50 / P95 / P99 over 100,000 mixed lookups (hit, deep subdomain hit, miss)
 * and asserts P99 <= 1.0 ms per docs/BENCHMARKS.md.
 */
public final class RuleMatchBenchmark {

    public static void main(String[] args) throws Exception {
        String blocklistPath = (args.length > 0) ? args[0] : "res/raw/blocklist.txt";
        BlocklistEngine engine = BlocklistEngine.getInstance();
        try (InputStream is = new FileInputStream(blocklistPath)) {
            engine.loadBuiltInFromStream(is);
        }

        String[] workload = new String[]{
                "googleads.g.doubleclick.net",
                "pagead2.googlesyndication.com",
                "a.b.c.d.ep1.adtrafficquality.google",
                "api.ad.xiaomi.com",
                "d.applovin.com",
                "www.google.com",
                "api.github.com",
                "play.googleapis.com",
                "frontia.ai",
                "cdn.cloudflare.example.org"
        };

        // Warmup JIT
        int sink = 0;
        for (int i = 0; i < 20_000; i++) {
            if (engine.shouldBlock(workload[i % workload.length])) sink++;
        }

        final int iterations = 100_000;
        long[] samplesNs = new long[iterations];
        for (int i = 0; i < iterations; i++) {
            String domain = workload[i % workload.length];
            long t0 = System.nanoTime();
            if (engine.shouldBlock(domain)) sink++;
            long t1 = System.nanoTime();
            samplesNs[i] = t1 - t0;
        }

        Arrays.sort(samplesNs);
        double p50Us = samplesNs[(int) (iterations * 0.50)] / 1000.0;
        double p95Us = samplesNs[(int) (iterations * 0.95)] / 1000.0;
        double p99Us = samplesNs[(int) (iterations * 0.99)] / 1000.0;
        double maxUs = samplesNs[iterations - 1] / 1000.0;

        System.out.printf(Locale.US,
                "RULE_MATCH_BENCH rules=%d n=%d p50=%.2fus p95=%.2fus p99=%.2fus max=%.2fus sink=%d%n",
                engine.getBuiltInRuleCount(), iterations, p50Us, p95Us, p99Us, maxUs, sink);

        if (p99Us > 1000.0) {
            throw new AssertionError("P99 latency exceeded 1.0 ms target: " + p99Us + " us");
        }
    }
}
