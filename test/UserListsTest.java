package com.waydefu.adshield;

import android.content.SharedPreferences;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** #39: limits, preview, one-step switch, persistence and export/import of the user's own lists. */
public final class UserListsTest {
    private static final BlocklistEngine ENGINE = BlocklistEngine.getInstance();

    public static void main(String[] args) throws Exception {
        limits();
        preview();
        roundTrip();
        manualAddsRespectTheLimit();
        oversizedOldListSurvives();
        persistence();
        lookupsNeverSeeHalfAnImport();
        System.out.println("ALL_USER_LISTS_TESTS_PASS");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private interface Action { void run() throws Exception; }

    /** The action must be refused and leave the lists exactly as they were. */
    private static void refused(String why, Action action) throws Exception {
        String before = ENGINE.exportUserListsText();
        long generation = ENGINE.getRulesGeneration();
        try {
            action.run();
        } catch (IOException e) {
            check(e.getMessage().contains(why), "reason should name " + why + ": " + e.getMessage());
            check(before.equals(ENGINE.exportUserListsText()) && generation == ENGINE.getRulesGeneration(),
                    "a refused import changes nothing: " + why);
            return;
        }
        throw new AssertionError("not refused: " + why);
    }

    private static void reset(Set<String> allow, Set<String> block) {
        ENGINE.addUserRulesInMemoryForTest(allow, block);
    }

    private static String blocks(int from, int to) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) sb.append("BLOCK h").append(i).append(".example.com\n");
        return sb.toString();
    }

    private static Set<String> hosts(int n) {
        Set<String> out = new HashSet<>();
        for (int i = 0; i < n; i++) out.add("h" + i + ".example.com");
        return out;
    }

    private static String repeat(char c, int n) {
        return new String(new char[n]).replace('\0', c);
    }

    private static void limits() throws Exception {
        reset(Set.of("keep.example"), Set.of());
        int max = UserLists.MAX_DOMAINS;
        check(ENGINE.planImport(blocks(0, max - 1)).merged.size() == max, "exactly the domain limit parses");
        ENGINE.applyImport(new Prefs().proxy, ENGINE.planImport(blocks(0, max - 1)), false);
        check(ENGINE.getUserBlacklistCount() == max - 1, "exactly the domain limit applies");
        reset(Set.of("keep.example"), Set.of());
        refused("個網域上限", () -> ENGINE.applyImport(new Prefs().proxy, ENGINE.planImport(blocks(0, max)), false));

        String line = "BLOCK a.example.com\n";
        String lines = line.repeat(UserLists.MAX_IMPORT_LINES);
        check(ENGINE.planImport(lines).repeated == UserLists.MAX_IMPORT_LINES - 1, "exactly the line limit");
        refused("行上限", () -> ENGINE.planImport(lines + line));

        String wide = "BLOCK a.example.com #";
        String full = wide + repeat('x', UserLists.MAX_LINE_CHARS - wide.length());
        check(ENGINE.planImport(full).added == 1, "exactly the line length limit");
        refused("第 2 行", () -> ENGINE.planImport("\n" + full + "x"));

        String padded = (repeat(' ', 900) + "\n").repeat(UserLists.MAX_IMPORT_BYTES / 901);
        padded += repeat(' ', UserLists.MAX_IMPORT_BYTES - padded.length());
        String exact = padded;
        ENGINE.planImport(exact);
        refused("KB 上限", () -> ENGINE.planImport(exact + " "));
        refused("KB 上限", () -> ENGINE.planImport("#" + ("中".repeat(300) + "\n#").repeat(600))); // bytes, not characters
        byte[] bytes = exact.getBytes(StandardCharsets.UTF_8);
        check(UserLists.read(new ByteArrayInputStream(bytes)).equals(exact), "a file at the limit reads whole");
        refused("KB 上限", () -> UserLists.read(new ByteArrayInputStream((exact + " ").getBytes(StandardCharsets.UTF_8))));
    }

    private static void preview() throws Exception {
        reset(Set.of("flip.example", "same.example"), Set.of("other.example"));
        String before = ENGINE.exportUserListsText();
        UserLists.Plan plan = ENGINE.planImport("\uFEFF# head\r\n"
                + "ALLOW same.example\r\n"
                + "BLOCK flip.example # was allowed\r\n"
                + "block\tNew.Example.\r\n"
                + "BLOCK new.example\r\n"
                + "ALLOW both.example\r\nBLOCK both.example\r\n"
                + "BLOCK 0.0.0.0 hosts.example\r\n"
                + "BLOCK _dns.under_score.example\r\n"
                + "BLOCK com\r\nBLOCK\r\nBLOCKED x.example\r\nBLOCK bad..example\r\n");
        check(plan.added == 4 && plan.switched == 1 && plan.unchanged == 1 && plan.repeated == 1 && plan.invalid == 4,
                "counts: " + plan.added + "/" + plan.switched + "/" + plan.unchanged + "/" + plan.repeated + "/" + plan.invalid);
        check(plan.conflicts.equals(Set.of("both.example")) && plan.replacement.blocked.contains("both.example"),
                "opposite lines are listed and the last one wins");
        check(plan.invalidSamples.size() == 3 && plan.invalidSamples.get(0).equals("第 10 行：BLOCK com"),
                "unusable lines are shown: " + plan.invalidSamples);
        check(plan.dropped() == 1, "replacing would drop other.example");
        check(before.equals(ENGINE.exportUserListsText()), "a preview changes nothing");

        ENGINE.applyImport(new Prefs().proxy, plan, false);
        check(ENGINE.getUserWhitelistSnapshot().equals(Set.of("same.example"))
                && ENGINE.getUserBlacklistSnapshot().equals(Set.of("flip.example", "new.example", "both.example",
                "hosts.example", "_dns.under_score.example", "other.example")), "merge result");
        check(!ENGINE.planImport(ENGINE.exportUserListsText()).mergeChanges(), "importing again finds nothing to do");
        refused("已變更", () -> ENGINE.applyImport(new Prefs().proxy, plan, false)); // confirmed twice or outdated
    }

    private static void roundTrip() throws Exception {
        // "local" and the non-ASCII name could be stored by older versions; they must not get lost either
        reset(Set.of("a.example", "local"), Set.of("b_c.example", "廣告.example"));
        String text = ENGINE.exportUserListsText();
        UserLists.Plan same = ENGINE.planImport(text);
        check(same.invalid == 0 && same.dropped() == 0 && same.unchanged == 4, "own export reads back completely");
        ENGINE.applyImport(new Prefs().proxy, same, true);
        check(text.equals(ENGINE.exportUserListsText()), "export, replace, export");

        reset(Set.of("a.example"), Set.of("b_c.example"));
        text = ENGINE.exportUserListsText();
        reset(Set.of(), Set.of());
        ENGINE.applyImport(new Prefs().proxy, ENGINE.planImport(text), false);
        check(text.equals(ENGINE.exportUserListsText()), "export into an empty app");
        ENGINE.applyImport(new Prefs().proxy, ENGINE.planImport("ALLOW only.example"), true);
        check(ENGINE.exportUserListsText().endsWith("Rules\nALLOW only.example\n"), "replace drops the rest");
    }

    private static void manualAddsRespectTheLimit() {
        reset(Set.of(), hosts(UserLists.MAX_DOMAINS - 1));
        check(ENGINE.addUserRule(null, "last.example", true) == BlocklistEngine.AddResult.ADDED, "last free place");
        long generation = ENGINE.getRulesGeneration();
        check(ENGINE.addUserRule(null, "more.example", false) == BlocklistEngine.AddResult.FULL
                && ENGINE.getUserWhitelistCount() == 0 && generation == ENGINE.getRulesGeneration(), "full");
        check(ENGINE.addUserRule(null, "last.example", false) == BlocklistEngine.AddResult.ADDED
                && ENGINE.getUserBlacklistCount() == UserLists.MAX_DOMAINS - 1, "switching still works when full");
        check(ENGINE.addUserRule(null, "com", true) == BlocklistEngine.AddResult.INVALID, "a bare label is refused");
        check(ENGINE.getUserListsNotice().isEmpty(), "no notice at the limit");
    }

    private static void oversizedOldListSurvives() throws Exception {
        Prefs prefs = new Prefs();
        int old = UserLists.MAX_DOMAINS + 2_000;
        prefs.disk.put("user_blacklist", hosts(old));
        ENGINE.loadPreferences(prefs.proxy);
        check(ENGINE.getUserBlacklistCount() == old && ENGINE.shouldBlock("x.h6999.example.com"), "all of it stays in force");
        check(ENGINE.getUserListsNotice().contains(String.valueOf(old)), "and the user is told");
        check(ENGINE.addUserRule(null, "more.example", true) == BlocklistEngine.AddResult.FULL, "but it cannot grow");
        refused("個網域上限", () -> ENGINE.applyImport(prefs.proxy, ENGINE.planImport("BLOCK more.example"), false));
        String export = ENGINE.exportUserListsText();
        check(ENGINE.planImport(export).unchanged == old, "it exports and reads back whole");
        ENGINE.removeFromBlacklist(null, "h0.example.com");
        check(ENGINE.getUserBlacklistCount() == old - 1, "single removals work");
        check(ENGINE.addUserRule(null, "h1.example.com", false) == BlocklistEngine.AddResult.ADDED
                && ENGINE.getUserBlacklistCount() == old - 2, "an entry can still switch lists");
        ENGINE.applyImport(prefs.proxy, ENGINE.planImport(blocks(0, UserLists.MAX_DOMAINS + 500)), true);
        check(ENGINE.getUserBlacklistCount() == UserLists.MAX_DOMAINS + 500, "it can shrink step by step");
        ENGINE.applyImport(prefs.proxy, ENGINE.planImport(blocks(0, 100)), true);
        check(ENGINE.getUserBlacklistCount() == 100 && ENGINE.getUserListsNotice().isEmpty(), "replace shrinks it");
    }

    private static void persistence() throws Exception {
        Prefs prefs = new Prefs();
        reset(Set.of(), Set.of());
        ENGINE.applyImport(prefs.proxy, ENGINE.planImport("ALLOW a.example\nBLOCK b.example"), false);
        String text = ENGINE.exportUserListsText();
        reset(Set.of(), Set.of());
        ENGINE.loadPreferences(prefs.proxy);
        check(text.equals(ENGINE.exportUserListsText()), "an import survives a restart");

        prefs.full = true;
        refused("無法寫入", () -> ENGINE.applyImport(prefs.proxy, ENGINE.planImport("BLOCK c.example"), false));
        prefs.full = false;
        ENGINE.loadPreferences(prefs.proxy);
        check(text.equals(ENGINE.exportUserListsText()), "a failed write does not come back after a restart");
    }

    private static void lookupsNeverSeeHalfAnImport() throws Exception {
        // first and last belong together in every version of the lists
        String a = "BLOCK first.example\n" + blocks(0, 4_000) + "BLOCK last.example\n";
        String b = "ALLOW first.example\n" + blocks(0, 4_000) + "ALLOW last.example\n";
        reset(Set.of("first.example", "last.example"), Set.of());
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger torn = new AtomicInteger(), lookups = new AtomicInteger();
        Thread reader = new Thread(() -> {
            while (!stop.get()) {
                long before = ENGINE.getRulesGeneration();
                Set<String> blocked = ENGINE.getUserBlacklistSnapshot(); // one read of the value
                if (blocked.contains("first.example") != blocked.contains("last.example")) torn.incrementAndGet();
                boolean first = ENGINE.shouldBlock("first.example"), last = ENGINE.shouldBlock("x.last.example");
                // two lookups may straddle a switch, which then has to be announced
                if (first != last) {
                    long deadline = System.nanoTime() + 2_000_000_000L;
                    while (ENGINE.getRulesGeneration() == before && System.nanoTime() < deadline) Thread.yield();
                    if (ENGINE.getRulesGeneration() == before) torn.incrementAndGet();
                }
                lookups.incrementAndGet();
            }
        });
        AtomicInteger notified = new AtomicInteger(), stale = new AtomicInteger();
        AtomicBoolean expect = new AtomicBoolean();
        Runnable listener = () -> { // where the DNS session drops its cache
            notified.incrementAndGet();
            if (ENGINE.shouldBlock("first.example") != expect.get()) stale.incrementAndGet();
        };
        ENGINE.addRulesChangedListener(listener);
        reader.start();
        Prefs prefs = new Prefs();
        int rounds = 200;
        for (int i = 0; i < rounds; i++) {
            expect.set(i % 2 == 0);
            ENGINE.applyImport(prefs.proxy, ENGINE.planImport(i % 2 == 0 ? a : b), false);
        }
        stop.set(true);
        reader.join();
        ENGINE.removeRulesChangedListener(listener);
        check(torn.get() == 0 && lookups.get() > 0, "half-applied lists seen: " + torn + " of " + lookups);
        check(notified.get() == rounds && stale.get() == 0, "one cache reset per import, after the switch");
        reset(Set.of(), Set.of());
    }

    /** SharedPreferences with the platform's behaviour: commit() changes memory first, then may fail on disk. */
    private static final class Prefs {
        final Map<String, Object> disk = new HashMap<>();
        boolean full;
        private final Map<String, Object> pending = new HashMap<>();
        private final SharedPreferences.Editor editor = proxy(SharedPreferences.Editor.class, (name, args) -> {
            switch (name) {
                case "putStringSet":
                    pending.put((String) args[0], new HashSet<>((Set<?>) args[1]));
                    return null; // replaced by the editor itself
                case "commit":
                case "apply":
                    disk.putAll(pending);
                    pending.clear();
                    return !full;
                default:
                    throw new AssertionError("Unexpected edit: " + name);
            }
        });
        final SharedPreferences proxy = proxy(SharedPreferences.class, (name, args) ->
                name.equals("edit") ? editorOf() : disk.getOrDefault(args[0], args[1]));

        private SharedPreferences.Editor editorOf() { return editor; }

        private interface Call { Object on(String name, Object[] args); }

        private static <T> T proxy(Class<T> type, Call call) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (self, method, args) -> {
                Object result = call.on(method.getName(), args);
                return result == null ? self : method.getReturnType() == void.class ? null : result;
            }));
        }
    }
}
