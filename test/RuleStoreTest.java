package com.waydefu.adshield;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Rule store consistency (#40): every update, rollback, reset and migration is stopped before each disk
 * step (process kill) and made to fail at each disk step (I/O error), then restarted and retried.
 */
public final class RuleStoreTest {

    private static final String BUILTIN = "builtin";
    private static final BlocklistEngine ENGINE = BlocklistEngine.getInstance();

    /** Not an Exception, so production error handling does not run: like a killed process. */
    private static final class Killed extends Error {
    }

    private interface Op {
        void run(File dir) throws Exception;
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    // ---- fixtures

    private static byte[] rules(int v) {
        return ("ad-1|v" + v + "-ad.example.com|Vendor|ad|global\n").getBytes(StandardCharsets.UTF_8);
    }

    private static RuleUpdateManager.Manifest manifest(int v) {
        return new RuleUpdateManager.Manifest(1, "v" + v, 1, 1, 0, rules(v).length,
                RuleUpdateManager.sha256Hex(rules(v)),
                "https://raw.githubusercontent.com/waydefu/adshield-vpn/main/rules/rules.txt", "");
    }

    private static Op update(int v) {
        return dir -> RuleUpdateManager.applyValidatedRules(dir, rules(v), manifest(v));
    }

    private static final Op ROLLBACK = RuleUpdateManager::rollbackToPrevious;
    private static final Op RESET = RuleUpdateManager::resetToBuiltIn;

    private static File newDir() throws IOException {
        File dir = Files.createTempDirectory("adshield-store-test").toFile();
        restart(dir);
        return dir;
    }

    private static File file(File dir, String name) {
        return new File(new File(dir, "rules_store"), name);
    }

    private static void put(File dir, String name, byte[] data) throws IOException {
        Files.createDirectories(file(dir, name).getParentFile().toPath());
        Files.write(file(dir, name).toPath(), data);
    }

    /** The two-file layout written up to 2.0.0-rc11. */
    private static void putLegacy(File dir, String slot, int rulesOf, int metaOf) throws IOException {
        put(dir, slot + "_rules.txt", rules(rulesOf));
        put(dir, slot + "_meta.txt", ("v" + metaOf + "\n" + RuleUpdateManager.sha256Hex(rules(metaOf)) + "\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    /** Same steps as BlocklistEngine.ensureInitialized. */
    private static String restart(File dir) {
        RuleUpdateManager.diskStep = null;
        BlocklistEngine.RuleSnapshot s = RuleUpdateManager.loadPersistedSnapshotOrNull(dir);
        if (s == null) ENGINE.restoreBuiltInSnapshot(); else ENGINE.swapActiveSnapshot(s);
        return live();
    }

    /** Version in use, after checking that the version, hash, count and matching rules agree. */
    private static String live() {
        BlocklistEngine.RuleSnapshot s = ENGINE.getActiveSnapshot();
        if (BlocklistEngine.SOURCE_BUILTIN.equals(s.source)) {
            check(ENGINE.shouldBlock("builtin-ad.example.com"), "built-in rules in effect");
            return BUILTIN;
        }
        int v = Integer.parseInt(s.version.substring(1));
        check(s.size() == 1 && s.sha256.equals(RuleUpdateManager.sha256Hex(rules(v))), "hash and count match " + s.version);
        check(ENGINE.shouldBlock("v" + v + "-ad.example.com"), s.version + " rules in effect");
        return s.version;
    }

    /** "Can roll back" must mean that rollback works and changes the version. */
    private static void checkRollbackOffer(File dir, String where) throws Exception {
        if (!RuleUpdateManager.hasPreviousSnapshot(dir)) return;
        String before = live();
        ROLLBACK.run(dir);
        check(!live().equals(before), where + ": offered rollback changes the version");
        check(restart(dir).equals(live()), where + ": rollback survives restart");
    }

    private static void delete(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) delete(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ---- interruption matrix

    /** Runs op on a fresh setup, stopping before disk step n, for every n. */
    private static int matrix(String name, Op setup, Op op, String before, String after) throws Exception {
        int steps = 0;
        for (boolean kill : new boolean[]{true, false}) {
            for (int n = 0; ; n++) {
                File dir = newDir();
                setup.run(dir);
                check(restart(dir).equals(before), name + ": setup boots " + before + ", got " + live());
                setup.run(dir); // undo any migration done by that boot, then load without migrating
                put(dir, "active_snapshot.txt.tmp", new byte[]{1}); // leftovers of an earlier kill
                put(dir, "previous_snapshot.txt.tmp", new byte[]{2});
                AtomicInteger left = new AtomicInteger(n);
                RuleUpdateManager.diskStep = (what, file) -> {
                    if (left.getAndDecrement() == 0) {
                        if (kill) throw new Killed();
                        throw new IOException("No space left on device");
                    }
                };
                String where = name + (kill ? " killed" : " failed") + " at step " + n;
                boolean threw = false;
                try {
                    op.run(dir);
                } catch (Killed | IOException e) {
                    threw = true;
                }
                RuleUpdateManager.diskStep = null;
                boolean reached = left.get() < 0;
                String now = live();
                if (!kill) check(now.equals(threw ? before : after), where + ": live " + now + ", threw=" + threw);
                String booted = restart(dir);
                check(booted.equals(before) || booted.equals(after), where + ": boots " + booted);
                if (!kill) check(booted.equals(now), where + ": disk " + booted + " differs from live " + now);
                check(RuleUpdateManager.getStoreNotice().isEmpty(), where + ": no damage reported");
                if (!reached) {
                    check(!threw && booted.equals(after), where + ": completes");
                    checkRollbackOffer(dir, where);
                    delete(dir);
                    break;
                }
                steps++;
                if (booted.equals(before)) {
                    op.run(dir);
                    check(live().equals(after) && restart(dir).equals(after), where + ": retry reaches " + after);
                }
                checkRollbackOffer(dir, where);
                delete(dir);
            }
        }
        return steps;
    }

    private static Op seq(Op... ops) {
        return dir -> {
            delete(new File(dir, "rules_store"));
            for (Op op : ops) op.run(dir);
        };
    }

    static void interruptions() throws Exception {
        Op two = seq(update(1), update(2));
        int steps = matrix("first download", seq(), update(1), BUILTIN, "v1");
        steps += matrix("second download", seq(update(1)), update(2), "v1", "v2");
        steps += matrix("update with two versions", two, update(3), "v2", "v3");
        steps += matrix("rollback", two, ROLLBACK, "v2", "v1");
        steps += matrix("reset", two, RESET, "v2", BUILTIN);
        steps += matrix("update after reset", seq(update(1), update(2), RESET), update(3), BUILTIN, "v3");
        check(steps > 12, "matrix covered disk steps: " + steps);
    }

    static void legacyInterruptions() throws Exception {
        Op legacy = seq(dir -> putLegacy(dir, "previous", 1, 1), dir -> putLegacy(dir, "active", 2, 2));
        matrix("legacy migration on boot", legacy, dir -> {
            BlocklistEngine.RuleSnapshot s = RuleUpdateManager.loadPersistedSnapshotOrNull(dir);
            check(s != null && "v2".equals(s.version), "legacy active loads during migration");
        }, "v2", "v2");
        matrix("legacy update", legacy, update(3), "v2", "v3");
        matrix("legacy rollback", legacy, ROLLBACK, "v2", "v1");

        File dir = newDir();
        legacy.run(dir);
        check(restart(dir).equals("v2"), "legacy store loads");
        String[] names = file(dir, "").list();
        Arrays.sort(names);
        check(Arrays.equals(names, new String[]{"active_snapshot.txt", "previous_snapshot.txt"}),
                "migrated to one file per version: " + Arrays.toString(names));
        ROLLBACK.run(dir);
        check(restart(dir).equals("v1"), "migrated previous version usable");
        delete(dir);
    }

    static void legacyMismatch() throws Exception {
        // rc11 killed between the active rules and its description
        File dir = newDir();
        putLegacy(dir, "previous", 1, 1);
        putLegacy(dir, "active", 3, 2);
        check(restart(dir).equals("v1"), "mismatched legacy pair falls back to previous");
        check(!RuleUpdateManager.getStoreNotice().isEmpty(), "fallback reason given");
        check(!RuleUpdateManager.hasPreviousSnapshot(dir), "the version in use is not offered as previous");
        update(4).run(dir);
        check(restart(dir).equals("v4"), "update replaces the damaged pair");
        ROLLBACK.run(dir);
        check(live().equals("v1") && restart(dir).equals("v1"), "damaged pair was not backed up over v1");
        delete(dir);
    }

    // ---- semantics

    static void resetSurvivesRestart() throws Exception {
        File dir = newDir();
        seq(update(1), update(2), RESET).run(dir);
        check(live().equals(BUILTIN), "reset is live");
        check(restart(dir).equals(BUILTIN), "reset survives restart, got " + live());
        check(RuleUpdateManager.getStoreNotice().isEmpty(), "reset is not reported as damage");
        check(RuleUpdateManager.hasPreviousSnapshot(dir), "previous version stays available after reset");
        ROLLBACK.run(dir);
        check(restart(dir).equals("v1"), "explicit rollback after reset");
        delete(dir);
    }

    static void repeatedRollback() throws Exception {
        File dir = newDir();
        seq(update(1), update(2), ROLLBACK).run(dir);
        check(live().equals("v1") && !RuleUpdateManager.hasPreviousSnapshot(dir), "one rollback per backup");
        try {
            ROLLBACK.run(dir);
            check(false, "second rollback must fail");
        } catch (IOException expected) {
            check(live().equals("v1") && restart(dir).equals("v1"), "failed rollback keeps v1");
        }
        update(1).run(dir);
        check(!RuleUpdateManager.hasPreviousSnapshot(dir), "re-applying the same version adds no backup");
        seq(update(1), update(2), update(2)).run(dir);
        ROLLBACK.run(dir);
        check(live().equals("v1"), "re-applying v2 keeps v1 as the rollback target");
        delete(dir);
    }

    static void damage() throws Exception {
        for (String slot : List.of("active", "previous")) {
            File probe = newDir();
            seq(update(1), update(2)).run(probe);
            int size = Files.readAllBytes(file(probe, slot + "_snapshot.txt").toPath()).length;
            delete(probe);
            for (int i = 0; i <= size; i++) { // flip every byte in turn; at i == size truncate instead
                File dir = newDir();
                seq(update(1), update(2)).run(dir);
                File f = file(dir, slot + "_snapshot.txt");
                byte[] data = Files.readAllBytes(f.toPath());
                if (i < size) data[i] ^= 1; else data = Arrays.copyOf(data, size / 2);
                Files.write(f.toPath(), data);
                String booted = restart(dir);
                check(!RuleUpdateManager.hasPreviousSnapshot(dir), slot + " byte " + i + ": no usable rollback target");
                if (slot.equals("active")) {
                    check(booted.equals("v1"), "damaged active falls back to previous");
                    check(RuleUpdateManager.getStoreNotice().contains("上一版"), "fallback reason given");
                } else {
                    check(booted.equals("v2") && RuleUpdateManager.getStoreNotice().isEmpty(), "active unaffected");
                }
                delete(dir);
            }
        }
        File dir = newDir();
        seq(update(1), update(2)).run(dir);
        put(dir, "active_snapshot.txt", new byte[0]);
        put(dir, "previous_snapshot.txt", new byte[]{'x'});
        check(restart(dir).equals(BUILTIN), "both damaged: built-in");
        check(RuleUpdateManager.getStoreNotice().contains("內建"), "built-in fallback reason given");
        RESET.run(dir);
        check(RuleUpdateManager.getStoreNotice().isEmpty() && restart(dir).equals(BUILTIN)
                && RuleUpdateManager.getStoreNotice().isEmpty(), "reset clears the damaged download");
        delete(dir);
    }

    /** A real failing write, not the injected one: the temporary path cannot be opened as a file. */
    static void blockedWrite() throws Exception {
        for (String slot : List.of("active", "previous")) {
            File dir = newDir();
            seq(update(1), update(2)).run(dir);
            put(dir, slot + "_snapshot.txt.tmp/occupied", new byte[]{1});
            try {
                update(3).run(dir);
                check(false, "blocked " + slot + " write must fail");
            } catch (IOException expected) {
                check(live().equals("v2") && restart(dir).equals("v2"), "blocked write keeps v2");
                ROLLBACK.run(dir);
                check(live().equals("v1"), "blocked write keeps the rollback target");
            }
            delete(dir);
        }
    }

    // ---- cancel and concurrency

    static void cancel() throws Exception {
        File dir = newDir();
        seq(update(1), update(2)).run(dir);
        // Cancelled while waiting for another operation to finish: listeners run inside the store lock.
        RuleUpdateManager.CancelToken token = new RuleUpdateManager.CancelToken();
        AtomicReference<Throwable> result = new AtomicReference<>();
        Thread waiting = new Thread(() -> {
            try {
                RuleUpdateManager.applyValidatedRules(dir, rules(4), manifest(4), token);
            } catch (Throwable t) {
                result.set(t);
            }
        });
        Runnable listener = () -> {
            waiting.start();
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (waiting.getState() != Thread.State.BLOCKED && waiting.isAlive() && System.nanoTime() < deadline) {
                Thread.yield();
            }
            token.cancel();
        };
        ENGINE.addRulesChangedListener(listener);
        try {
            update(3).run(dir);
        } finally {
            ENGINE.removeRulesChangedListener(listener);
        }
        waiting.join();
        check(result.get() instanceof IOException, "cancel before commit is honoured: " + result.get());
        check(live().equals("v3") && restart(dir).equals("v3"), "cancelled update changed nothing");
        ROLLBACK.run(dir);
        check(live().equals("v2"), "cancelled update kept the rollback target");
        delete(dir);
    }

    static void concurrency() throws Exception {
        File dir = newDir();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        // Runs on each swap, inside the operation that made it.
        Runnable diskMatchesLive = () -> {
            try {
                String live = live();
                BlocklistEngine.RuleSnapshot disk = RuleUpdateManager.loadPersistedSnapshotOrNull(dir);
                check(live.equals(disk == null ? BUILTIN : disk.version), "disk and live differ at swap: " + live);
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        };
        ENGINE.addRulesChangedListener(diskMatchesLive);
        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) {
            Random random = new Random(40 + t);
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 100; i++) {
                    int pick = random.nextInt(6);
                    try {
                        if (pick == 0) RESET.run(dir);
                        else if (pick == 1) ROLLBACK.run(dir);
                        else if (pick == 2) RuleUpdateManager.hasPreviousSnapshot(dir);
                        else update(1 + random.nextInt(5)).run(dir);
                    } catch (IOException e) {
                        if (pick != 1 || !"No previous snapshot available".equals(e.getMessage())) {
                            failure.compareAndSet(null, e);
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                }
            });
        }
        for (Thread t : threads) t.start();
        for (Thread t : threads) t.join();
        ENGINE.removeRulesChangedListener(diskMatchesLive);
        if (failure.get() != null) throw new AssertionError("FAIL: concurrent operations", failure.get());
        String live = live();
        check(restart(dir).equals(live), "disk matches live after concurrent operations");
        delete(dir);
    }

    public static void main(String[] args) throws Exception {
        ENGINE.loadBuiltInFromStream(new ByteArrayInputStream(
                "b-1|builtin-ad.example.com|Vendor|ad|global\n".getBytes(StandardCharsets.UTF_8)));
        interruptions();
        legacyInterruptions();
        legacyMismatch();
        resetSurvivesRestart();
        repeatedRollback();
        damage();
        blockedWrite();
        cancel();
        concurrency();
        System.out.println("ALL_RULE_STORE_TESTS_PASS");
    }
}
