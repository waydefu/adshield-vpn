import com.waydefu.adshield.BlocklistEngine;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Compares the current rules with rc11 on the frozen host test set (rules/coverage/hosts.tsv).
 * Counts hostnames only: it says nothing about ads served from a site's own hosts or about requests that skip local DNS.
 * Usage: CoverageTest coverageDir currentRules [--misses]
 */
public final class CoverageTest {
    private static final List<String> SETS = Arrays.asList("dev", "normal", "holdout");
    private static final List<String> EXPECT = Arrays.asList("block", "allow", "undecided");

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError("FAIL: " + msg);
    }

    /** Rule domain that blocks each host, through the same engine the app uses. */
    private static Map<String, String> blockedBy(Path rules, List<String[]> cases) throws Exception {
        String text = new String(Files.readAllBytes(rules), StandardCharsets.UTF_8);
        int parsed = BlocklistEngine.parseSnapshot(text, "test", "test", "", true).size();
        BlocklistEngine engine = BlocklistEngine.getInstance();
        engine.loadBuiltInFromStream(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
        check(engine.getActiveRuleCount() == parsed, "engine did not load " + rules);
        Map<String, String> out = new TreeMap<>();
        for (String[] c : cases) {
            BlocklistEngine.MatchResult m = engine.match(c[2]);
            if (m.blocked) out.put(c[2], m.matchedDomain);
        }
        return out;
    }

    private static Set<String> domains(Path rules) throws Exception {
        String text = new String(Files.readAllBytes(rules), StandardCharsets.UTF_8);
        return BlocklistEngine.parseSnapshot(text, "test", "test", "", true).byDomain.keySet();
    }

    public static void main(String[] args) throws Exception {
        Path dir = Paths.get(args[0]);
        Path baseline = dir.resolve("rules-rc11.txt");
        Path current = Paths.get(args[1]);
        boolean listMisses = args.length > 2 && "--misses".equals(args[2]);

        List<String[]> cases = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<String, String> verdicts = new TreeMap<>();
        for (String line : Files.readAllLines(dir.resolve("hosts.tsv"), StandardCharsets.UTF_8)) {
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] c = line.split("\t", -1);
            check(c.length == 7, "7 columns expected: " + line);
            for (String field : c) check(!field.trim().isEmpty(), "empty field: " + line);
            check(SETS.contains(c[0]) && EXPECT.contains(c[1]), "unknown set or verdict: " + line);
            check(BlocklistEngine.isValidDomain(c[2]) && c[2].equals(BlocklistEngine.normalizeDomain(c[2])), "bad host: " + line);
            check(c[5].matches("20\\d\\d-\\d\\d-\\d\\d"), "bad date: " + line);
            check(seen.add(c[0] + " " + c[2]), "host listed twice in one set: " + line);
            String other = verdicts.put(c[2], c[1]);
            check(other == null || other.equals(c[1]), "conflicting verdicts for " + c[2]);
            cases.add(c);
        }

        Map<String, String> before = blockedBy(baseline, cases);
        Map<String, String> after = blockedBy(current, cases);

        System.out.println("Host coverage, rc11 -> current (hosts, not requests):");
        for (String set : SETS) {
            int[] n = new int[3], a = new int[3], b = new int[3];
            for (String[] c : cases) {
                if (!c[0].equals(set)) continue;
                int e = EXPECT.indexOf(c[1]);
                n[e]++;
                if (before.containsKey(c[2])) a[e]++;
                if (after.containsKey(c[2])) b[e]++;
            }
            System.out.printf("  %-8s hit/should-block %d -> %d of %d | false block/should-allow %d -> %d of %d | undecided blocked %d -> %d of %d%n",
                    set, a[0], b[0], n[0], a[1], b[1], n[1], a[2], b[2], n[2]);
            check(n[0] > 0 && n[1] > 0, set + " needs hosts to block and hosts to allow");
            check(set.equals("normal") || b[0] > a[0], set + " must improve on rc11");
        }

        Set<String> misses = new TreeSet<>();
        Set<String> useful = new HashSet<>();
        for (String[] c : cases) {
            String host = c[2], rule = after.get(host);
            if (c[1].equals("block")) {
                check(rule != null || !before.containsKey(host), "rc11 blocked it, current rules do not: " + host);
                if (rule == null) misses.add(host); else useful.add(rule);
            } else {
                check(rule == null, c[1] + " host is blocked: " + host + " by " + rule);
            }
        }
        Set<String> unproven = new TreeSet<>(domains(current));
        unproven.removeAll(domains(baseline));
        unproven.removeAll(useful);
        check(unproven.isEmpty(), "rules added since rc11 need an observed host in hosts.tsv: " + unproven);

        System.out.println("  still missed: " + misses.size() + " hosts" + (listMisses ? "" : " (add --misses to list them)"));
        if (listMisses) for (String host : misses) System.out.println("    " + host);
        System.out.println("CoverageTest PASSED");
    }
}
