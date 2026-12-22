package com.waydefu.adshield;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The user's own allow and block lists as one immutable value, so a lookup sees a whole version or the
 * next one and never a half-applied import. A domain is in at most one of the two lists.
 */
final class UserLists {
    /** Most domains both lists may hold together. Bigger lists from older versions keep working but cannot grow. */
    static final int MAX_DOMAINS = 5_000;
    static final int MAX_IMPORT_BYTES = 512 * 1024;
    static final int MAX_IMPORT_LINES = 20_000;
    static final int MAX_LINE_CHARS = 1_000;
    static final UserLists EMPTY = new UserLists(new HashSet<>(), new HashSet<>());

    final Set<String> allowed;
    final Set<String> blocked;

    /** Takes over both sets; the caller must not touch them again. */
    UserLists(Set<String> allowed, Set<String> blocked) {
        this.allowed = Collections.unmodifiableSet(allowed);
        this.blocked = Collections.unmodifiableSet(blocked);
    }

    int size() {
        return allowed.size() + blocked.size();
    }

    boolean contains(String domain) {
        return allowed.contains(domain) || blocked.contains(domain);
    }

    /** Whether a change from this to next respects the limit. An oversized old list may still shrink or switch. */
    boolean mayBecome(UserLists next) {
        return next.size() <= Math.max(MAX_DOMAINS, size());
    }

    UserLists with(String domain, boolean block) {
        UserLists next = without(domain, true, true);
        Set<String> a = new HashSet<>(next.allowed), b = new HashSet<>(next.blocked);
        (block ? b : a).add(domain);
        return new UserLists(a, b);
    }

    UserLists without(String domain, boolean fromAllowed, boolean fromBlocked) {
        Set<String> a = new HashSet<>(allowed), b = new HashSet<>(blocked);
        if (fromAllowed) a.remove(domain);
        if (fromBlocked) b.remove(domain);
        return new UserLists(a, b);
    }

    String export() {
        StringBuilder sb = new StringBuilder("# AdShield Custom Rules\n");
        List<String> sorted = new ArrayList<>(allowed);
        Collections.sort(sorted);
        for (String d : sorted) sb.append("ALLOW ").append(d).append('\n');
        sorted = new ArrayList<>(blocked);
        Collections.sort(sorted);
        for (String d : sorted) sb.append("BLOCK ").append(d).append('\n');
        return sb.toString();
    }

    /** Like a rule domain, plus the underscore that real DNS names use. A bare label would cover a whole TLD. */
    static boolean isValid(String domain) {
        return BlocklistEngine.isValidDomain(domain.replace('_', 'x'));
    }

    /** Reads a whole import, or throws as soon as it is over the size limit. */
    static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) >= 0; ) {
            out.write(buf, 0, n);
            if (out.size() > MAX_IMPORT_BYTES) throw tooBig();
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static IOException tooBig() {
        return new IOException("內容超過 " + MAX_IMPORT_BYTES / 1024 + " KB 上限");
    }

    /** What an import would do. Nothing changes until BlocklistEngine.applyImport takes it. */
    static final class Plan {
        final UserLists base;
        /** The current lists with the import on top, and the import on its own. */
        final UserLists merged, replacement;
        int added, switched, unchanged, repeated, invalid;
        /** Domains the text both allows and blocks (the last line wins), and the first unusable lines. */
        final Set<String> conflicts = new LinkedHashSet<>();
        final List<String> invalidSamples = new ArrayList<>();

        /** Parses text against the current lists; throws with a user-facing reason when a limit is exceeded. */
        Plan(UserLists base, String text) throws IOException {
            this.base = base;
            if (text.length() > MAX_IMPORT_BYTES
                    || text.getBytes(StandardCharsets.UTF_8).length > MAX_IMPORT_BYTES) throw tooBig();
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            Map<String, Boolean> wanted = new HashMap<>(); // domain -> block?
            BufferedReader lines = new BufferedReader(new StringReader(text));
            int number = 0;
            for (String raw; (raw = lines.readLine()) != null; ) {
                if (++number > MAX_IMPORT_LINES) throw new IOException("超過 " + MAX_IMPORT_LINES + " 行上限");
                if (raw.length() > MAX_LINE_CHARS) {
                    throw new IOException("第 " + number + " 行超過 " + MAX_LINE_CHARS + " 字元上限");
                }
                int hash = raw.indexOf('#');
                String line = (hash >= 0 ? raw.substring(0, hash) : raw).trim();
                if (line.isEmpty()) continue;
                boolean block = line.regionMatches(true, 0, "BLOCK", 0, 5);
                boolean known = (block || line.regionMatches(true, 0, "ALLOW", 0, 5))
                        && line.length() > 5 && Character.isWhitespace(line.charAt(5));
                String domain = known ? BlocklistEngine.normalizeDomain(line.substring(6).replace('\t', ' ')) : "";
                // an entry the user already has stays importable, so an export always reads back
                if (domain.isEmpty() || !isValid(domain) && !base.contains(domain)) {
                    invalid++;
                    if (invalidSamples.size() < 3) {
                        invalidSamples.add("第 " + number + " 行：" + (line.length() > 40 ? line.substring(0, 40) + "…" : line));
                    }
                    continue;
                }
                Boolean before = wanted.put(domain, block);
                if (before == null) continue;
                if (before == block) repeated++;
                else conflicts.add(domain);
            }
            Set<String> a = new HashSet<>(base.allowed), b = new HashSet<>(base.blocked);
            Set<String> onlyA = new HashSet<>(), onlyB = new HashSet<>();
            for (Map.Entry<String, Boolean> e : wanted.entrySet()) {
                String domain = e.getKey();
                boolean block = e.getValue();
                if ((block ? base.blocked : base.allowed).contains(domain)) unchanged++;
                else if ((block ? base.allowed : base.blocked).contains(domain)) switched++;
                else added++;
                (block ? a : b).remove(domain);
                (block ? b : a).add(domain);
                (block ? onlyB : onlyA).add(domain);
            }
            merged = new UserLists(a, b);
            replacement = new UserLists(onlyA, onlyB);
        }

        boolean mergeChanges() { return added + switched > 0; }

        /** Entries the user has now that the import does not mention. */
        int dropped() { return base.size() - switched - unchanged; }
    }
}
