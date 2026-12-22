package com.waydefu.adshield;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Manual-only HTTPS rule update, SHA-256 integrity verification, atomic disk swap, and rollback manager.
 * Zero background scheduling or polling; every network fetch is explicitly triggered and cancellable by the user.
 * Integrity check verifies SHA-256 against the trusted HTTPS manifest (not an independent detached signature).
 */
public final class RuleUpdateManager {

    public static final String TRUSTED_HOST = "raw.githubusercontent.com";
    public static final String TRUSTED_PATH_PREFIX = "/waydefu/adshield-vpn/";
    public static final String DEFAULT_MANIFEST_URL =
            "https://raw.githubusercontent.com/waydefu/adshield-vpn/main/rules/manifest.json";

    public static final int SUPPORTED_FORMAT_VERSION = 1;
    public static final int MAX_MANIFEST_BYTES = 16 * 1024;
    public static final int MAX_RULES_BYTES = 512 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 10000;

    private static final String DIR_RULES = "rules_store";
    // One file per slot, replaced by a single rename: SHA-256 of the rest, version, then the rules.
    // No active file means the built-in rules are active; boot reads "previous" only when "active" is damaged.
    private static final String ACTIVE = "active";
    private static final String PREVIOUS = "previous";
    private static final String SNAPSHOT = "_snapshot.txt";
    // Up to 2.0.0-rc11 a slot was two files, which an interrupted write could leave mismatched.
    private static final String LEGACY_RULES = "_rules.txt";
    private static final String LEGACY_META = "_meta.txt";
    private static final int MAX_HEADER_BYTES = 1024;

    /** Serialises update, rollback, reset and boot load, so disk and live rules change together. */
    private static final Object STORE_LOCK = new Object();
    private static volatile String storeNotice = "";

    /** Test seam: called before every disk mutation; may throw to simulate a failure or a kill. */
    interface DiskStep {
        void before(String op, String fileName) throws IOException;
    }

    static volatile DiskStep diskStep;

    private static final class Stored {
        final byte[] file;
        final BlocklistEngine.RuleSnapshot snapshot;

        Stored(byte[] file, BlocklistEngine.RuleSnapshot snapshot) {
            this.file = file;
            this.snapshot = snapshot;
        }
    }

    public static final class Manifest {
        public final int formatVersion;
        public final String version;
        public final int ruleCount;
        public final int added;
        public final int removed;
        public final int sizeBytes;
        public final String sha256;
        public final String url;
        public final String notes;

        public Manifest(
                int formatVersion,
                String version,
                int ruleCount,
                int added,
                int removed,
                int sizeBytes,
                String sha256,
                String url,
                String notes) {
            this.formatVersion = formatVersion;
            this.version = version;
            this.ruleCount = ruleCount;
            this.added = added;
            this.removed = removed;
            this.sizeBytes = sizeBytes;
            this.sha256 = sha256;
            this.url = url;
            this.notes = notes;
        }
    }

    public static final class CancelToken {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile HttpURLConnection activeConn;

        public void cancel() {
            cancelled.set(true);
            HttpURLConnection c = activeConn;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        void bind(HttpURLConnection conn) {
            this.activeConn = conn;
            if (cancelled.get() && conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private RuleUpdateManager() {}

    public static boolean isTrustedHttpsUrl(String urlStr) {
        if (urlStr == null || urlStr.isEmpty()) return false;
        try {
            URI uri = URI.create(urlStr.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme())) return false;
            if (!TRUSTED_HOST.equalsIgnoreCase(uri.getHost())) return false;
            String path = uri.getPath();
            return path != null && path.startsWith(TRUSTED_PATH_PREFIX) && !path.contains("..");
        } catch (Exception e) {
            return false;
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Parses and validates a flat JSON manifest without external dependencies.
     */
    public static Manifest parseManifest(String json) {
        if (json == null || json.length() > MAX_MANIFEST_BYTES) {
            throw new IllegalArgumentException("Manifest empty or exceeds size cap");
        }
        Map<String, String> fields = parseFlatJson(json);
        int formatVersion = parseIntField(fields, "formatVersion", -1);
        if (formatVersion != SUPPORTED_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported manifest formatVersion: " + formatVersion);
        }
        String version = requireString(fields, "version");
        if (version.length() > 64 || version.indexOf('\n') >= 0 || version.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid manifest version");
        }
        int ruleCount = parseIntField(fields, "ruleCount", -1);
        int added = parseIntField(fields, "added", 0);
        int removed = parseIntField(fields, "removed", 0);
        int sizeBytes = parseIntField(fields, "sizeBytes", -1);
        String sha256 = requireString(fields, "sha256").toLowerCase(Locale.US);
        String url = requireString(fields, "url");
        String notes = fields.containsKey("notes") ? fields.get("notes") : "";

        if (ruleCount <= 0 || ruleCount > BlocklistEngine.MAX_RULE_COUNT) {
            throw new IllegalArgumentException("Invalid manifest ruleCount: " + ruleCount);
        }
        if (sizeBytes <= 0 || sizeBytes > MAX_RULES_BYTES) {
            throw new IllegalArgumentException("Invalid manifest sizeBytes: " + sizeBytes);
        }
        if (sha256.length() != 64 || !sha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid manifest sha256");
        }
        if (!isTrustedHttpsUrl(url)) {
            throw new IllegalArgumentException("Untrusted rules URL: " + url);
        }
        return new Manifest(formatVersion, version, ruleCount, added, removed, sizeBytes, sha256, url, notes);
    }

    public static Manifest fetchManifest(String manifestUrl, CancelToken cancelToken) throws IOException {
        if (!isTrustedHttpsUrl(manifestUrl)) {
            throw new IllegalArgumentException("Untrusted manifest URL");
        }
        byte[] bytes = downloadHttpsBytes(manifestUrl, MAX_MANIFEST_BYTES, cancelToken);
        return parseManifest(new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * Downloads, verifies SHA-256 + strict rule format, persists atomically with previous backup,
     * and hot-swaps BlocklistEngine without stopping VPN. Cancelling is honoured until the commit starts.
     */
    public static BlocklistEngine.RuleSnapshot downloadAndApply(
            File appFilesDir, Manifest manifest, CancelToken cancelToken) throws IOException {
        if (manifest == null || !isTrustedHttpsUrl(manifest.url)) {
            throw new IllegalArgumentException("Invalid manifest");
        }
        byte[] rawBytes = downloadHttpsBytes(manifest.url, Math.min(manifest.sizeBytes + 4096, MAX_RULES_BYTES), cancelToken);
        if (rawBytes.length != manifest.sizeBytes) {
            throw new IllegalArgumentException(
                    "Downloaded size mismatch: expected " + manifest.sizeBytes + ", got " + rawBytes.length);
        }
        return applyValidatedRules(appFilesDir, rawBytes, manifest, cancelToken);
    }

    /**
     * Validates raw bytes against manifest (SHA-256, ruleCount, strict domain/category/uniqueness),
     * backs up the active snapshot to previous if it is intact, writes atomically, and hot-swaps
     * BlocklistEngine. On failure the old rules stay live and on disk.
     */
    public static BlocklistEngine.RuleSnapshot applyValidatedRules(
            File appFilesDir, byte[] rawBytes, Manifest manifest) throws IOException {
        return applyValidatedRules(appFilesDir, rawBytes, manifest, null);
    }

    static BlocklistEngine.RuleSnapshot applyValidatedRules(
            File appFilesDir, byte[] rawBytes, Manifest manifest, CancelToken cancelToken) throws IOException {
        if (rawBytes == null || rawBytes.length == 0 || rawBytes.length > MAX_RULES_BYTES) {
            throw new IllegalArgumentException("Rules payload size out of bounds");
        }
        String actualHash = sha256Hex(rawBytes);
        if (!actualHash.equalsIgnoreCase(manifest.sha256)) {
            throw new IllegalArgumentException("SHA-256 mismatch: expected " + manifest.sha256 + ", got " + actualHash);
        }
        String text = new String(rawBytes, StandardCharsets.UTF_8);
        BlocklistEngine.RuleSnapshot snap = BlocklistEngine.parseSnapshot(
                text, manifest.version, BlocklistEngine.SOURCE_MANUAL_UPDATE, actualHash, true);
        if (snap.size() != manifest.ruleCount) {
            throw new IllegalArgumentException(
                    "Rule count mismatch: manifest=" + manifest.ruleCount + ", parsed=" + snap.size());
        }

        byte[] next = encode(manifest.version, rawBytes);
        File dir = new File(appFilesDir, DIR_RULES);
        synchronized (STORE_LOCK) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                throw new IOException("Cancelled by user");
            }
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("Unable to create rules_store directory");
            }
            migrateLegacy(dir, PREVIOUS);
            migrateLegacy(dir, ACTIVE);
            Stored current = null;
            try {
                current = readSlot(dir, ACTIVE);
            } catch (IOException damaged) {
                // Never back up a damaged file: the existing previous version stays the rollback target.
            }
            if (current == null || !Arrays.equals(current.file, next)) {
                try {
                    // Both files are complete on disk before either rename, so a full disk changes nothing.
                    writeTmp(dir, ACTIVE, next);
                    if (current != null) {
                        writeTmp(dir, PREVIOUS, current.file);
                        rename(tmpFile(dir, PREVIOUS), slotFile(dir, PREVIOUS));
                    }
                    rename(tmpFile(dir, ACTIVE), slotFile(dir, ACTIVE));
                } catch (IOException e) {
                    deleteQuietly(tmpFile(dir, ACTIVE));
                    deleteQuietly(tmpFile(dir, PREVIOUS));
                    throw e;
                }
            }
            storeNotice = "";
            BlocklistEngine.getInstance().swapActiveSnapshot(snap);
            deleteLegacy(dir, ACTIVE);
            if (current != null) deleteLegacy(dir, PREVIOUS);
        }
        return snap;
    }

    /** True only when an intact previous version exists and differs from the rules now in use. */
    public static boolean hasPreviousSnapshot(File appFilesDir) {
        try {
            Stored prev = readSlot(new File(appFilesDir, DIR_RULES), PREVIOUS);
            if (prev == null) return false;
            BlocklistEngine.RuleSnapshot live = BlocklistEngine.getInstance().getActiveSnapshot();
            return !(prev.snapshot.version.equals(live.version) && prev.snapshot.sha256.equals(live.sha256));
        } catch (IOException damaged) {
            return false;
        }
    }

    /**
     * Rolls back to the previous downloaded snapshot atomically without stopping VPN.
     * The previous file becomes the active one, so repeated rollback doesn't loop.
     */
    public static BlocklistEngine.RuleSnapshot rollbackToPrevious(File appFilesDir) throws IOException {
        File dir = new File(appFilesDir, DIR_RULES);
        synchronized (STORE_LOCK) {
            migrateLegacy(dir, PREVIOUS);
            Stored prev = readSlot(dir, PREVIOUS);
            if (prev == null) throw new IOException("No previous snapshot available");
            rename(slotFile(dir, PREVIOUS), slotFile(dir, ACTIVE));
            storeNotice = "";
            BlocklistEngine.getInstance().swapActiveSnapshot(prev.snapshot);
            deleteLegacy(dir, ACTIVE);
            return prev.snapshot;
        }
    }

    /**
     * Resets active rules back to the built-in offline ruleset shipped inside the APK.
     * The previous version stays available for an explicit rollback; a restart does not load it.
     */
    public static void resetToBuiltIn(File appFilesDir) throws IOException {
        File dir = new File(appFilesDir, DIR_RULES);
        synchronized (STORE_LOCK) {
            deleteOrThrow(legacyFile(dir, ACTIVE, LEGACY_RULES));
            deleteOrThrow(legacyFile(dir, ACTIVE, LEGACY_META));
            deleteOrThrow(slotFile(dir, ACTIVE));
            storeNotice = "";
            BlocklistEngine.getInstance().restoreBuiltInSnapshot();
        }
    }

    /**
     * Loads the persisted active snapshot on boot. Returns null (built-in rules) when none is active.
     * If it is damaged, tries the previous snapshot, then built-in, and says why in {@link #getStoreNotice()}.
     */
    public static BlocklistEngine.RuleSnapshot loadPersistedSnapshotOrNull(File appFilesDir) {
        File dir = new File(appFilesDir, DIR_RULES);
        synchronized (STORE_LOCK) {
            storeNotice = "";
            for (String slot : new String[]{PREVIOUS, ACTIVE}) {
                try {
                    migrateLegacy(dir, slot);
                } catch (IOException ignored) {
                    // The legacy files are untouched and still load below; retried on the next boot.
                }
            }
            try {
                Stored active = readSlot(dir, ACTIVE);
                return active == null ? null : active.snapshot;
            } catch (IOException damaged) {
                try {
                    Stored prev = readSlot(dir, PREVIOUS);
                    if (prev != null) {
                        storeNotice = "已下載的規則檔損壞，目前改用上一版";
                        return prev.snapshot;
                    }
                } catch (IOException alsoDamaged) {
                    // Fall through to built-in.
                }
                storeNotice = "已下載的規則檔損壞，目前改用內建規則";
                return null;
            }
        }
    }

    /** Why boot did not use the last downloaded rules, or empty. Cleared by an update, rollback or reset. */
    public static String getStoreNotice() {
        return storeNotice;
    }

    private static File slotFile(File dir, String slot) {
        return new File(dir, slot + SNAPSHOT);
    }

    private static File tmpFile(File dir, String slot) {
        return new File(dir, slot + SNAPSHOT + ".tmp");
    }

    private static File legacyFile(File dir, String slot, String suffix) {
        return new File(dir, slot + suffix);
    }

    private static byte[] encode(String version, byte[] rules) {
        byte[] head = (version + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = Arrays.copyOf(head, head.length + rules.length);
        System.arraycopy(rules, 0, body, head.length, rules.length);
        byte[] digest = (sha256Hex(body) + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] out = Arrays.copyOf(digest, digest.length + body.length);
        System.arraycopy(body, 0, out, digest.length, body.length);
        return out;
    }

    /** Returns null when the slot is empty; throws when it holds anything other than a complete snapshot. */
    private static Stored readSlot(File dir, String slot) throws IOException {
        File file = slotFile(dir, slot);
        File legacyRules = legacyFile(dir, slot, LEGACY_RULES);
        File legacyMeta = legacyFile(dir, slot, LEGACY_META);
        byte[] data;
        String version;
        byte[] rules;
        if (file.exists()) {
            data = readFileBytes(file, MAX_RULES_BYTES + MAX_HEADER_BYTES);
            int rulesAt = 65;
            while (rulesAt < data.length && data[rulesAt] != '\n') rulesAt++;
            if (rulesAt >= data.length) throw new IOException("Truncated snapshot");
            version = new String(data, 65, rulesAt - 65, StandardCharsets.UTF_8);
            rules = Arrays.copyOfRange(data, rulesAt + 1, data.length);
            if (!Arrays.equals(data, encode(version, rules))) throw new IOException("Snapshot integrity check failed");
        } else if (legacyRules.exists() || legacyMeta.exists()) {
            String[] meta = new String(readFileBytes(legacyMeta, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8)
                    .split("\\r?\\n");
            rules = readFileBytes(legacyRules, MAX_RULES_BYTES);
            if (meta.length < 2 || !meta[1].trim().equalsIgnoreCase(sha256Hex(rules))) {
                throw new IOException("Snapshot integrity check failed");
            }
            version = meta[0].trim();
            data = encode(version, rules);
        } else {
            return null;
        }
        try {
            return new Stored(data, BlocklistEngine.parseSnapshot(new String(rules, StandardCharsets.UTF_8),
                    version, BlocklistEngine.SOURCE_MANUAL_UPDATE, sha256Hex(rules), true));
        } catch (IllegalArgumentException e) {
            throw new IOException("Snapshot rules invalid: " + e.getMessage());
        }
    }

    /** Rewrites an intact two-file slot as one file, then removes the old pair. A damaged pair is left as is. */
    private static void migrateLegacy(File dir, String slot) throws IOException {
        if (!slotFile(dir, slot).exists()) {
            Stored legacy;
            try {
                legacy = readSlot(dir, slot);
            } catch (IOException damaged) {
                return;
            }
            if (legacy == null) return;
            writeTmp(dir, slot, legacy.file);
            rename(tmpFile(dir, slot), slotFile(dir, slot));
        }
        deleteLegacy(dir, slot);
    }

    private static void deleteLegacy(File dir, String slot) {
        deleteQuietly(legacyFile(dir, slot, LEGACY_RULES));
        deleteQuietly(legacyFile(dir, slot, LEGACY_META));
    }

    private static byte[] downloadHttpsBytes(String urlStr, int maxBytes, CancelToken cancelToken) throws IOException {
        if (cancelToken != null && cancelToken.isCancelled()) {
            throw new IOException("Cancelled by user");
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false); // Never follow redirects off trusted host
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "AdShield-Android");
            if (cancelToken != null) cancelToken.bind(conn);

            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }
            try (InputStream is = conn.getInputStream()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                int total = 0;
                while ((n = is.read(buf)) != -1) {
                    if (cancelToken != null && cancelToken.isCancelled()) {
                        throw new IOException("Cancelled by user");
                    }
                    total += n;
                    if (total > maxBytes) {
                        throw new IOException("Download exceeds size limit (" + maxBytes + " bytes)");
                    }
                    baos.write(buf, 0, n);
                }
                return baos.toByteArray();
            }
        } finally {
            if (cancelToken != null) cancelToken.bind(null);
            if (conn != null) conn.disconnect();
        }
    }

    private static void step(String op, File f) throws IOException {
        DiskStep hook = diskStep;
        if (hook != null) hook.before(op, f.getName());
    }

    private static void writeTmp(File dir, String slot, byte[] data) throws IOException {
        File tmp = tmpFile(dir, slot);
        step("write", tmp);
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.getFD().sync();
        } catch (IOException e) {
            deleteQuietly(tmp);
            throw e;
        }
    }

    private static void rename(File from, File to) throws IOException {
        step("rename", to);
        // rename(2) replaces the target in one step; never delete the target first.
        if (!from.renameTo(to)) throw new IOException("Atomic rename failed for " + to.getName());
    }

    private static byte[] readFileBytes(File file, int maxBytes) throws IOException {
        long len = file.length();
        if (len <= 0 || len > maxBytes) {
            throw new IOException("File size out of bounds: " + len);
        }
        byte[] out = new byte[(int) len];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < out.length) {
                int r = fis.read(out, off, out.length - off);
                if (r < 0) break;
                off += r;
            }
            if (off != out.length) throw new IOException("Short read");
        }
        return out;
    }

    private static void deleteOrThrow(File f) throws IOException {
        if (!f.exists()) return;
        step("delete", f);
        if (!f.delete()) throw new IOException("Unable to delete " + f.getName());
    }

    private static void deleteQuietly(File f) {
        try {
            deleteOrThrow(f);
        } catch (IOException ignored) {
        }
    }

    private static String requireString(Map<String, String> map, String key) {
        String v = map.get(key);
        if (v == null || v.trim().isEmpty()) {
            throw new IllegalArgumentException("Missing manifest field: " + key);
        }
        return v.trim();
    }

    private static int parseIntField(Map<String, String> map, String key, int defVal) {
        String v = map.get(key);
        if (v == null || v.trim().isEmpty()) return defVal;
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer field " + key + ": " + v);
        }
    }

    // shortcut: flat JSON only (no nested objects/arrays), upgrade if manifest schema adds nested fields.
    private static Map<String, String> parseFlatJson(String json) {
        Map<String, String> out = new HashMap<>();
        int i = 0;
        int n = json.length();
        while (i < n && json.charAt(i) != '{') i++;
        if (i >= n) throw new IllegalArgumentException("Not a JSON object");
        i++;
        while (i < n) {
            i = skipWs(json, i);
            if (i >= n || json.charAt(i) == '}') break;
            if (json.charAt(i) == ',') {
                i++;
                continue;
            }
            if (json.charAt(i) != '"') throw new IllegalArgumentException("Expected key quote at " + i);
            int[] next = new int[1];
            String key = readJsonString(json, i, next);
            i = skipWs(json, next[0]);
            if (i >= n || json.charAt(i) != ':') throw new IllegalArgumentException("Expected ':' at " + i);
            i = skipWs(json, i + 1);
            if (i >= n) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = json.charAt(i);
            if (c == '"') {
                String val = readJsonString(json, i, next);
                out.put(key, val);
                i = next[0];
            } else {
                int start = i;
                while (i < n && json.charAt(i) != ',' && json.charAt(i) != '}' && !Character.isWhitespace(json.charAt(i))) {
                    i++;
                }
                out.put(key, json.substring(start, i));
            }
        }
        return out;
    }

    private static int skipWs(String s, int i) {
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static String readJsonString(String s, int startQuote, int[] nextPos) {
        StringBuilder sb = new StringBuilder();
        int i = startQuote + 1;
        while (i < s.length()) {
            char c = s.charAt(i++);
            if (c == '"') {
                nextPos[0] = i;
                return sb.toString();
            }
            if (c == '\\' && i < s.length()) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    default: sb.append(esc); break;
                }
            } else {
                sb.append(c);
            }
        }
        throw new IllegalArgumentException("Unterminated JSON string");
    }
}
