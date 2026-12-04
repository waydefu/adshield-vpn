package com.waydefu.adshield;

import android.content.SharedPreferences;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public final class LegacyPreferencesTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        // v1.0.2 adshield_rules entries, before scope_mode or encrypted DNS settings existed.
        Map<String, Object> legacy = new HashMap<>(Map.of(
                "user_whitelist", Set.of("allow.example"),
                "user_blacklist", Set.of("block.example"),
                "single_app_mode", true,
                "target_package", "com.example.app"));
        SharedPreferences preferences = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, method, values) -> {
                    switch (method.getName()) {
                        case "getString":
                        case "getStringSet":
                        case "getBoolean":
                            return legacy.getOrDefault(values[0], values[1]);
                        default:
                            throw new AssertionError("Unexpected preference operation: " + method.getName());
                    }
                });
        BlocklistEngine engine = BlocklistEngine.getInstance();
        engine.loadPreferences(preferences);
        check(engine.getUserWhitelistSnapshot().equals(Set.of("allow.example")), "v1.0.2 allow list lost");
        check(engine.getUserBlacklistSnapshot().equals(Set.of("block.example")), "v1.0.2 block list lost");
        check(engine.getScopeMode() == BlocklistEngine.ScopeMode.ONLY, "v1.0.2 single-app scope lost");
        check(engine.getTargetPackage().equals("com.example.app"), "v1.0.2 app selection lost");
        legacy.put("single_app_mode", false);
        engine.loadPreferences(preferences);
        check(engine.getScopeMode() == BlocklistEngine.ScopeMode.ALL, "v1.0.2 all-app scope lost");
        System.out.println("ALL_LEGACY_PREFERENCES_TESTS_PASS");
    }
}
