package com.waydefu.adshield;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * High-speed suffix blocklist engine with structured rule metadata (id, provider, category, region),
 * atomic hot-swap snapshots (zero VPN interruption), and persistent user whitelist/blacklist.
 */
public final class BlocklistEngine {

    public static final String CAT_AD = "ad";
    public static final String CAT_TRACKER = "tracker";
    public static final String CAT_ANALYTICS = "analytics";
    public static final String CAT_SYSTEM_AD = "system_ad";
    public static final String CAT_UNKNOWN = "unknown";

    public static final String PROVIDER_UNKNOWN = "Unknown";
    public static final String SOURCE_BUILTIN = "builtin";
    public static final String SOURCE_MANUAL_UPDATE = "manual_update";
    public static final String BUILTIN_VERSION = "2026.12.04-w1";
    public static final int MAX_RULE_COUNT = 5000;

    private static final String PREFS_NAME = "adshield_rules";
    private static final String KEY_WHITELIST = "user_whitelist";
    private static final String KEY_BLACKLIST = "user_blacklist";
    private static final String KEY_SINGLE_APP_MODE = "single_app_mode";
    private static final String KEY_TARGET_PACKAGE = "target_package";
    private static final String KEY_SCOPE_MODE = "scope_mode";
    private static final String KEY_EXCLUDED_PACKAGES = "excluded_packages";
    private static final String KEY_DISABLED_CATEGORIES = "disabled_categories";
    private static final String KEY_BLOCK_KNOWN_DOH = "block_known_doh";
    private static final String KEY_UPSTREAM_MODE = "upstream_mode";
    private static final String KEY_CUSTOM_DOT = "custom_dot_spec";

    public enum ScopeMode {
        ALL,      // System-wide (disallows only self)
        EXCLUDE,  // System-wide except excludedPackages (+ self)
        ONLY      // Single target package only (uses addAllowedApplication exclusively)
    }

    private static final Set<String> KNOWN_DOH_DOMAINS = Collections.unmodifiableSet(new HashSet<>(java.util.Arrays.asList(
            "dns.google",
            "cloudflare-dns.com",
            "mozilla.cloudflare-dns.com",
            "dns.quad9.net",
            "doh.opendns.com",
            "dns.nextdns.io"
    )));

    public static final class RuleEntry {
        public final String id;
        public final String domain;
        public final String provider;
        public final String category;
        public final String region;

        public RuleEntry(String id, String domain, String provider, String category, String region) {
            this.id = id;
            this.domain = domain;
            this.provider = provider;
            this.category = category;
            this.region = region;
        }
    }

    public static final class MatchResult {
        public final boolean blocked;
        public final String ruleId;
        public final String matchedDomain;
        public final String provider;
        public final String category;
        public final String region;
        public final boolean customRule;

        private MatchResult(
                boolean blocked,
                String ruleId,
                String matchedDomain,
                String provider,
                String category,
                String region,
                boolean customRule) {
            this.blocked = blocked;
            this.ruleId = ruleId;
            this.matchedDomain = matchedDomain;
            this.provider = provider;
            this.category = category;
            this.region = region;
            this.customRule = customRule;
        }

        public static MatchResult allowed() {
            return new MatchResult(false, "", "", "", "", "", false);
        }

        public static MatchResult customBlocked(String matchedDomain) {
            // Never guess provider/category for user-added custom blacklist entries.
            return new MatchResult(true, "custom", matchedDomain, PROVIDER_UNKNOWN, CAT_UNKNOWN, "", true);
        }

        public static MatchResult ruleBlocked(RuleEntry entry) {
            return new MatchResult(
                    true,
                    entry.id,
                    entry.domain,
                    entry.provider,
                    entry.category,
                    entry.region,
                    false);
        }
    }

    /**
     * Immutable rule index swapped atomically via volatile reference so VPN reads never block.
     */
    public static final class RuleSnapshot {
        public final String version;
        public final String source;
        public final String sha256;
        public final Map<String, RuleEntry> byDomain;

        public RuleSnapshot(String version, String source, String sha256, Map<String, RuleEntry> byDomain) {
            this.version = version;
            this.source = source;
            this.sha256 = sha256;
            this.byDomain = Collections.unmodifiableMap(byDomain);
        }

        public int size() {
            return byDomain.size();
        }
    }

    private static final BlocklistEngine INSTANCE = new BlocklistEngine();

    private volatile RuleSnapshot builtInSnapshot = new RuleSnapshot(BUILTIN_VERSION, SOURCE_BUILTIN, "", Collections.emptyMap());
    private volatile RuleSnapshot activeSnapshot = builtInSnapshot;
    private final AtomicLong rulesGeneration = new AtomicLong(0L);
    private final CopyOnWriteArrayList<Runnable> changeListeners = new CopyOnWriteArrayList<>();

    private final Set<String> userBlocked = ConcurrentHashMap.newKeySet();
    private final Set<String> userAllowed = ConcurrentHashMap.newKeySet();
    private final Set<String> excludedPackages = ConcurrentHashMap.newKeySet();
    private final Set<String> disabledCategories = ConcurrentHashMap.newKeySet();

    private volatile boolean initialized = false;
    private volatile ScopeMode scopeMode = ScopeMode.ALL;
    private volatile String targetPackage = "";
    private volatile boolean blockKnownDoh = false;
    private volatile UpstreamDnsResolver.Mode upstreamMode = UpstreamDnsResolver.Mode.PLAIN;
    private volatile String customDotSpec = "";

    private BlocklistEngine() {}

    public static BlocklistEngine getInstance() {
        return INSTANCE;
    }

    public void addRulesChangedListener(Runnable listener) {
        changeListeners.addIfAbsent(listener);
    }

    public void removeRulesChangedListener(Runnable listener) {
        changeListeners.remove(listener);
    }

    public long getRulesGeneration() {
        return rulesGeneration.get();
    }

    public synchronized void ensureInitialized(Context context) {
        if (initialized) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        loadBuiltIn(appCtx);
        // Attempt to load persisted manually-updated snapshot; safely fall back to previous or built-in.
        RuleSnapshot persisted = RuleUpdateManager.loadPersistedSnapshotOrNull(appCtx.getFilesDir());
        if (persisted != null) {
            activeSnapshot = persisted;
        } else {
            activeSnapshot = builtInSnapshot;
        }

        loadPreferences(appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE));
        initialized = true;
    }

    void loadPreferences(SharedPreferences prefs) {
        Set<String> savedAllow = prefs.getStringSet(KEY_WHITELIST, Collections.emptySet());
        Set<String> savedBlock = prefs.getStringSet(KEY_BLACKLIST, Collections.emptySet());
        userAllowed.clear();
        for (String d : savedAllow) {
            String n = normalizeDomain(d);
            if (!n.isEmpty()) userAllowed.add(n);
        }
        userBlocked.clear();
        for (String d : savedBlock) {
            String n = normalizeDomain(d);
            if (!n.isEmpty()) userBlocked.add(n);
        }
        boolean legacySingle = prefs.getBoolean(KEY_SINGLE_APP_MODE, false);
        targetPackage = prefs.getString(KEY_TARGET_PACKAGE, "").trim();
        String scopeStr = prefs.getString(KEY_SCOPE_MODE, legacySingle ? ScopeMode.ONLY.name() : ScopeMode.ALL.name());
        try {
            scopeMode = ScopeMode.valueOf(scopeStr);
        } catch (IllegalArgumentException e) {
            scopeMode = ScopeMode.ALL;
        }
        excludedPackages.clear();
        for (String p : prefs.getStringSet(KEY_EXCLUDED_PACKAGES, Collections.emptySet())) {
            String cp = p.trim();
            if (!cp.isEmpty()) excludedPackages.add(cp);
        }
        disabledCategories.clear();
        for (String c : prefs.getStringSet(KEY_DISABLED_CATEGORIES, Collections.emptySet())) {
            disabledCategories.add(normalizeCategory(c));
        }
        blockKnownDoh = prefs.getBoolean(KEY_BLOCK_KNOWN_DOH, false);
        upstreamMode = UpstreamDnsResolver.Mode.fromName(prefs.getString(KEY_UPSTREAM_MODE, UpstreamDnsResolver.Mode.PLAIN.name()));
        customDotSpec = prefs.getString(KEY_CUSTOM_DOT, "").trim();
    }

    /**
     * Loads rules from an arbitrary stream (also usable in JVM unit tests).
     */
    public synchronized void loadBuiltInFromStream(InputStream is) {
        try {
            RuleSnapshot snap = parseSnapshot(is, BUILTIN_VERSION, SOURCE_BUILTIN, "", false);
            builtInSnapshot = snap;
            activeSnapshot = snap;
            notifyRulesChanged();
        } catch (Exception ignored) {
        }
    }

    private void loadBuiltIn(Context context) {
        try (InputStream is = context.getResources().openRawResource(R.raw.blocklist)) {
            RuleSnapshot snap = parseSnapshot(is, BUILTIN_VERSION, SOURCE_BUILTIN, "", false);
            builtInSnapshot = snap;
            activeSnapshot = snap;
        } catch (Exception ignored) {
        }
    }

    /**
     * Parses and strictly validates rule text.
     * Supports structured lines (`id|domain|provider|category|region`) and legacy plain domain lines.
     */
    public static RuleSnapshot parseSnapshot(
            String text, String version, String source, String sha256, boolean strict) {
        return parseSnapshot(
                new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)),
                version,
                source,
                sha256,
                strict);
    }

    public static RuleSnapshot parseSnapshot(
            InputStream is, String version, String source, String sha256, boolean strict) {
        Map<String, RuleEntry> map = new HashMap<>(512);
        Set<String> seenIds = new HashSet<>(512);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String rawLine;
            int lineNum = 0;
            int autoId = 0;
            while ((rawLine = br.readLine()) != null) {
                lineNum++;
                int hash = rawLine.indexOf('#');
                String line = (hash >= 0 ? rawLine.substring(0, hash) : rawLine).trim();
                if (line.isEmpty()) continue;

                RuleEntry entry;
                if (line.indexOf('|') >= 0) {
                    String[] parts = line.split("\\|", -1);
                    if (parts.length < 4 || parts.length > 5) {
                        if (strict) throw new IllegalArgumentException("Malformed rule at line " + lineNum);
                        continue;
                    }
                    String id = parts[0].trim();
                    String domain = normalizeDomain(parts[1]);
                    String provider = parts[2].trim();
                    String category = normalizeCategory(parts[3]);
                    String region = (parts.length == 5) ? parts[4].trim().toLowerCase(Locale.US) : "";

                    if (!isValidDomain(domain)) {
                        if (strict) throw new IllegalArgumentException("Invalid domain at line " + lineNum + ": " + parts[1]);
                        continue;
                    }
                    if (id.isEmpty()) {
                        if (strict) throw new IllegalArgumentException("Empty rule ID at line " + lineNum);
                        id = "r-" + (++autoId);
                    }
                    if (strict && !seenIds.add(id)) {
                        throw new IllegalArgumentException("Duplicate rule ID at line " + lineNum + ": " + id);
                    }
                    if (provider.isEmpty()) provider = PROVIDER_UNKNOWN;
                    if (strict && CAT_UNKNOWN.equals(category) && !CAT_UNKNOWN.equalsIgnoreCase(parts[3].trim())) {
                        throw new IllegalArgumentException("Invalid category at line " + lineNum + ": " + parts[3]);
                    }
                    entry = new RuleEntry(id, domain, provider, category, region);
                } else {
                    String domain = normalizeDomain(line);
                    if (!isValidDomain(domain)) {
                        if (strict) throw new IllegalArgumentException("Invalid domain at line " + lineNum + ": " + line);
                        continue;
                    }
                    entry = new RuleEntry("legacy-" + (++autoId), domain, PROVIDER_UNKNOWN, CAT_UNKNOWN, "");
                }

                if (map.containsKey(entry.domain)) {
                    if (strict) {
                        throw new IllegalArgumentException("Duplicate domain at line " + lineNum + ": " + entry.domain);
                    }
                    continue;
                }
                if (map.size() >= MAX_RULE_COUNT) {
                    if (strict) {
                        throw new IllegalArgumentException("Rule count exceeds limit (" + MAX_RULE_COUNT + ")");
                    }
                    break;
                }
                map.put(entry.domain, entry);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse rules: " + e.getMessage(), e);
        }

        if (strict && map.isEmpty()) {
            throw new IllegalArgumentException("Ruleset contains zero valid rules");
        }
        return new RuleSnapshot(version, source, sha256, map);
    }

    public static String normalizeCategory(String raw) {
        if (raw == null) return CAT_UNKNOWN;
        String c = raw.trim().toLowerCase(Locale.US);
        switch (c) {
            case CAT_AD:
            case CAT_TRACKER:
            case CAT_ANALYTICS:
            case CAT_SYSTEM_AD:
                return c;
            default:
                return CAT_UNKNOWN;
        }
    }

    public static boolean isValidDomain(String domain) {
        if (domain == null || domain.length() < 3 || domain.length() > 253) return false;
        if (domain.indexOf('.') < 0) return false;
        int labelLen = 0;
        for (int i = 0; i < domain.length(); i++) {
            char ch = domain.charAt(i);
            if (ch == '.') {
                if (labelLen == 0 || labelLen > 63 || domain.charAt(i - 1) == '-') return false;
                labelLen = 0;
            } else if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '-') {
                if (labelLen == 0 && ch == '-') return false;
                labelLen++;
            } else {
                return false;
            }
        }
        return labelLen > 0 && labelLen <= 63 && domain.charAt(domain.length() - 1) != '-';
    }

    public static String normalizeDomain(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        int spaceIdx = s.lastIndexOf(' ');
        if (spaceIdx >= 0) {
            s = s.substring(spaceIdx + 1).trim();
        }
        if (s.startsWith("http://")) s = s.substring(7);
        else if (s.startsWith("https://")) s = s.substring(8);
        int slashIdx = s.indexOf('/');
        if (slashIdx >= 0) s = s.substring(0, slashIdx);
        while (s.startsWith(".")) s = s.substring(1);
        while (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /**
     * Atomically switches active rule snapshot without stopping VPN and notifies cache listeners.
     */
    public void swapActiveSnapshot(RuleSnapshot newSnapshot) {
        if (newSnapshot == null) return;
        activeSnapshot = newSnapshot;
        notifyRulesChanged();
    }

    public void restoreBuiltInSnapshot() {
        activeSnapshot = builtInSnapshot;
        notifyRulesChanged();
    }

    public RuleSnapshot getActiveSnapshot() {
        return activeSnapshot;
    }

    public RuleSnapshot getBuiltInSnapshot() {
        return builtInSnapshot;
    }

    /**
     * Checks domain against whitelist -> custom blacklist -> active snapshot (most-specific suffix first).
     */
    public MatchResult match(String rawDomain) {
        if (rawDomain == null || rawDomain.isEmpty()) {
            return MatchResult.allowed();
        }
        String domain = normalizeDomain(rawDomain);
        if (domain.isEmpty()) {
            return MatchResult.allowed();
        }
        if (findMatchedSuffix(domain, userAllowed) != null) {
            return MatchResult.allowed();
        }
        String customMatched = findMatchedSuffix(domain, userBlocked);
        if (customMatched != null) {
            return MatchResult.customBlocked(customMatched);
        }
        if (blockKnownDoh) {
            String dohMatched = findMatchedSuffix(domain, KNOWN_DOH_DOMAINS);
            if (dohMatched != null) {
                return MatchResult.ruleBlocked(
                        new RuleEntry("doh-guard", dohMatched, "DoH Bypass", CAT_TRACKER, "global"));
            }
        }
        Map<String, RuleEntry> table = activeSnapshot.byDomain;
        if (table.isEmpty()) {
            return MatchResult.allowed();
        }
        String current = domain;
        while (true) {
            RuleEntry entry = table.get(current);
            if (entry != null) {
                if (disabledCategories.contains(entry.category)) {
                    return MatchResult.allowed();
                }
                return MatchResult.ruleBlocked(entry);
            }
            int dot = current.indexOf('.');
            if (dot < 0 || dot + 1 >= current.length()) {
                return MatchResult.allowed();
            }
            current = current.substring(dot + 1);
        }
    }

    public boolean isWhitelisted(String rawDomain) {
        if (rawDomain == null || rawDomain.isEmpty()) return false;
        String domain = normalizeDomain(rawDomain);
        return !domain.isEmpty() && findMatchedSuffix(domain, userAllowed) != null;
    }

    public boolean shouldBlock(String rawDomain) {
        return match(rawDomain).blocked;
    }

    private static String findMatchedSuffix(String domain, Set<String> set) {
        if (set.isEmpty()) return null;
        String current = domain;
        while (true) {
            if (set.contains(current)) {
                return current;
            }
            int dot = current.indexOf('.');
            if (dot < 0 || dot + 1 >= current.length()) {
                return null;
            }
            current = current.substring(dot + 1);
        }
    }

    public void addToWhitelist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userBlocked.remove(d);
        userAllowed.add(d);
        persistUserLists(context);
        notifyRulesChanged();
    }

    public void removeFromWhitelist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userAllowed.remove(d);
        persistUserLists(context);
        notifyRulesChanged();
    }

    public void addToBlacklist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userAllowed.remove(d);
        userBlocked.add(d);
        persistUserLists(context);
        notifyRulesChanged();
    }

    public void removeFromBlacklist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userBlocked.remove(d);
        persistUserLists(context);
        notifyRulesChanged();
    }

    // For JVM tests without Android Context
    public void addUserRulesInMemoryForTest(Set<String> whitelist, Set<String> blacklist) {
        userAllowed.clear();
        if (whitelist != null) {
            for (String d : whitelist) {
                String n = normalizeDomain(d);
                if (!n.isEmpty()) userAllowed.add(n);
            }
        }
        userBlocked.clear();
        if (blacklist != null) {
            for (String d : blacklist) {
                String n = normalizeDomain(d);
                if (!n.isEmpty()) userBlocked.add(n);
            }
        }
        notifyRulesChanged();
    }

    private void persistUserLists(Context context) {
        if (context == null) return;
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putStringSet(KEY_WHITELIST, new HashSet<>(userAllowed))
                .putStringSet(KEY_BLACKLIST, new HashSet<>(userBlocked))
                .apply();
    }

    private void notifyRulesChanged() {
        rulesGeneration.incrementAndGet();
        for (Runnable r : changeListeners) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public ScopeMode getScopeMode() {
        if (scopeMode == ScopeMode.ONLY && targetPackage.isEmpty()) return ScopeMode.ALL;
        return scopeMode;
    }

    public boolean isSingleAppMode() {
        return getScopeMode() == ScopeMode.ONLY;
    }

    public String getTargetPackage() {
        return targetPackage;
    }

    public Set<String> getExcludedPackagesSnapshot() {
        return new HashSet<>(excludedPackages);
    }

    public void setSingleAppTarget(Context context, boolean enabled, String pkg) {
        String cleanPkg = (pkg == null) ? "" : pkg.trim();
        this.targetPackage = cleanPkg;
        this.scopeMode = (enabled && !cleanPkg.isEmpty()) ? ScopeMode.ONLY : ScopeMode.ALL;
        persistScope(context);
    }

    public void setExcludePackages(Context context, Set<String> pkgs) {
        excludedPackages.clear();
        if (pkgs != null) {
            for (String p : pkgs) {
                String cp = (p == null) ? "" : p.trim();
                if (!cp.isEmpty() && cp.contains(".")) excludedPackages.add(cp);
            }
        }
        scopeMode = excludedPackages.isEmpty() ? ScopeMode.ALL : ScopeMode.EXCLUDE;
        persistScope(context);
    }

    private void persistScope(Context context) {
        if (context == null) return;
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_SCOPE_MODE, scopeMode.name())
                .putBoolean(KEY_SINGLE_APP_MODE, scopeMode == ScopeMode.ONLY)
                .putString(KEY_TARGET_PACKAGE, targetPackage)
                .putStringSet(KEY_EXCLUDED_PACKAGES, new HashSet<>(excludedPackages))
                .apply();
    }

    public boolean isCategoryEnabled(String category) {
        return !disabledCategories.contains(normalizeCategory(category));
    }

    public void setCategoryEnabled(Context context, String category, boolean enabled) {
        String cat = normalizeCategory(category);
        if (enabled) disabledCategories.remove(cat);
        else disabledCategories.add(cat);
        if (context != null) {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putStringSet(KEY_DISABLED_CATEGORIES, new HashSet<>(disabledCategories)).apply();
        }
        notifyRulesChanged();
    }

    public boolean isBlockKnownDoh() {
        return blockKnownDoh;
    }

    public void setBlockKnownDoh(Context context, boolean enabled) {
        this.blockKnownDoh = enabled;
        if (context != null) {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit().putBoolean(KEY_BLOCK_KNOWN_DOH, enabled).apply();
        }
        notifyRulesChanged();
    }

    public UpstreamDnsResolver.Mode getUpstreamMode() {
        return upstreamMode;
    }

    public String getCustomDotSpec() {
        return customDotSpec;
    }

    public void setUpstreamConfig(Context context, UpstreamDnsResolver.Mode mode, String customSpec) {
        this.upstreamMode = (mode != null) ? mode : UpstreamDnsResolver.Mode.PLAIN;
        this.customDotSpec = (customSpec != null) ? customSpec.trim() : "";
        if (context != null) {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs.edit()
                    .putString(KEY_UPSTREAM_MODE, this.upstreamMode.name())
                    .putString(KEY_CUSTOM_DOT, this.customDotSpec)
                    .apply();
        }
        notifyRulesChanged();
    }

    public String exportUserListsText() {
        StringBuilder sb = new StringBuilder("# AdShield Custom Rules\n");
        java.util.List<String> allows = new java.util.ArrayList<>(userAllowed);
        java.util.Collections.sort(allows);
        for (String d : allows) sb.append("ALLOW ").append(d).append('\n');
        java.util.List<String> blocks = new java.util.ArrayList<>(userBlocked);
        java.util.Collections.sort(blocks);
        for (String d : blocks) sb.append("BLOCK ").append(d).append('\n');
        return sb.toString();
    }

    /**
     * Imports user-initiated ALLOW/BLOCK lines with strict domain validation; returns imported count.
     */
    public int importUserListsText(Context context, String text) {
        if (text == null || text.trim().isEmpty()) return 0;
        int imported = 0;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String upper = line.toUpperCase(Locale.US);
            if (upper.startsWith("ALLOW ")) {
                String dom = normalizeDomain(line.substring(6));
                if (isValidDomain(dom)) {
                    userBlocked.remove(dom);
                    userAllowed.add(dom);
                    imported++;
                }
            } else if (upper.startsWith("BLOCK ")) {
                String dom = normalizeDomain(line.substring(6));
                if (isValidDomain(dom)) {
                    userAllowed.remove(dom);
                    userBlocked.add(dom);
                    imported++;
                }
            }
        }
        if (imported > 0) {
            persistUserLists(context);
            notifyRulesChanged();
        }
        return imported;
    }

    public int getActiveRuleCount() {
        return activeSnapshot.size();
    }

    public int getBuiltInRuleCount() {
        return activeSnapshot.size();
    }

    public int getUserBlacklistCount() {
        return userBlocked.size();
    }

    public int getUserWhitelistCount() {
        return userAllowed.size();
    }

    public Set<String> getUserBlacklistSnapshot() {
        return new HashSet<>(userBlocked);
    }

    public Set<String> getUserWhitelistSnapshot() {
        return new HashSet<>(userAllowed);
    }
}
