package com.waydefu.adshield;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * High-speed domain & suffix blocklist matcher with persistent user whitelist/blacklist
 * and optional single-app targeting.
 */
public final class BlocklistEngine {

    private static final String PREFS_NAME = "adshield_rules";
    private static final String KEY_WHITELIST = "user_whitelist";
    private static final String KEY_BLACKLIST = "user_blacklist";
    private static final String KEY_SINGLE_APP_MODE = "single_app_mode";
    private static final String KEY_TARGET_PACKAGE = "target_package";

    private static final BlocklistEngine INSTANCE = new BlocklistEngine();

    private final Set<String> builtInBlocked = ConcurrentHashMap.newKeySet();
    private final Set<String> userBlocked = ConcurrentHashMap.newKeySet();
    private final Set<String> userAllowed = ConcurrentHashMap.newKeySet();

    private volatile boolean initialized = false;
    private volatile boolean singleAppMode = false;
    private volatile String targetPackage = "";

    private BlocklistEngine() {}

    public static BlocklistEngine getInstance() {
        return INSTANCE;
    }

    public synchronized void ensureInitialized(Context context) {
        if (initialized) {
            return;
        }
        Context appCtx = context.getApplicationContext();
        loadBuiltIn(appCtx);
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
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
        singleAppMode = prefs.getBoolean(KEY_SINGLE_APP_MODE, false);
        targetPackage = prefs.getString(KEY_TARGET_PACKAGE, "").trim();
        initialized = true;
    }

    /**
     * Loads rules from an arbitrary stream (also usable in JVM unit tests).
     */
    public synchronized void loadBuiltInFromStream(InputStream is) {
        builtInBlocked.clear();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                int hash = line.indexOf('#');
                if (hash >= 0) {
                    line = line.substring(0, hash);
                }
                String domain = normalizeDomain(line);
                if (!domain.isEmpty()) {
                    builtInBlocked.add(domain);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void loadBuiltIn(Context context) {
        try (InputStream is = context.getResources().openRawResource(R.raw.blocklist)) {
            loadBuiltInFromStream(is);
        } catch (Exception ignored) {
        }
    }

    public static String normalizeDomain(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.US);
        // Strip optional hosts prefix like "0.0.0.0 " or "127.0.0.1 "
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
     * Checks domain and all parent suffixes in O(label_count) time.
     * User whitelist always wins over built-in and user blacklists.
     */
    public boolean shouldBlock(String rawDomain) {
        if (rawDomain == null || rawDomain.isEmpty()) {
            return false;
        }
        String domain = normalizeDomain(rawDomain);
        if (domain.isEmpty()) {
            return false;
        }
        if (matchesSetOrSuffix(domain, userAllowed)) {
            return false;
        }
        if (matchesSetOrSuffix(domain, userBlocked)) {
            return true;
        }
        return matchesSetOrSuffix(domain, builtInBlocked);
    }

    private static boolean matchesSetOrSuffix(String domain, Set<String> set) {
        if (set.isEmpty()) return false;
        String current = domain;
        while (true) {
            if (set.contains(current)) {
                return true;
            }
            int dot = current.indexOf('.');
            if (dot < 0 || dot + 1 >= current.length()) {
                return false;
            }
            current = current.substring(dot + 1);
        }
    }

    public void addToWhitelist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userBlocked.remove(d);
        userAllowed.add(d);
        persistRules(context);
    }

    public void removeFromWhitelist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userAllowed.remove(d);
        persistRules(context);
    }

    public void addToBlacklist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userAllowed.remove(d);
        userBlocked.add(d);
        persistRules(context);
    }

    public void removeFromBlacklist(Context context, String rawDomain) {
        String d = normalizeDomain(rawDomain);
        if (d.isEmpty()) return;
        userBlocked.remove(d);
        persistRules(context);
    }

    private void persistRules(Context context) {
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putStringSet(KEY_WHITELIST, new HashSet<>(userAllowed))
                .putStringSet(KEY_BLACKLIST, new HashSet<>(userBlocked))
                .apply();
    }

    public boolean isSingleAppMode() {
        return singleAppMode && !targetPackage.isEmpty();
    }

    public String getTargetPackage() {
        return targetPackage;
    }

    public void setSingleAppTarget(Context context, boolean enabled, String pkg) {
        String cleanPkg = (pkg == null) ? "" : pkg.trim();
        this.targetPackage = cleanPkg;
        this.singleAppMode = enabled && !cleanPkg.isEmpty();
        SharedPreferences prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putBoolean(KEY_SINGLE_APP_MODE, this.singleAppMode)
                .putString(KEY_TARGET_PACKAGE, this.targetPackage)
                .apply();
    }

    public int getBuiltInRuleCount() {
        return builtInBlocked.size();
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
