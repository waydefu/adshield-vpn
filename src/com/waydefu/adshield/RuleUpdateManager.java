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
    private static final String FILE_ACTIVE = "active_rules.txt";
    private static final String FILE_ACTIVE_META = "active_meta.txt";
    private static final String FILE_PREV = "previous_rules.txt";
    private static final String FILE_PREV_META = "previous_meta.txt";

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
     * and hot-swaps BlocklistEngine without stopping VPN.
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
        return applyValidatedRules(appFilesDir, rawBytes, manifest);
    }

    /**
     * Validates raw bytes against manifest (SHA-256, ruleCount, strict domain/category/uniqueness),
     * backs up current active snapshot to previous, writes atomically, and hot-swaps BlocklistEngine.
     */
    public static BlocklistEngine.RuleSnapshot applyValidatedRules(
            File appFilesDir, byte[] rawBytes, Manifest manifest) throws IOException {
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

        File dir = new File(appFilesDir, DIR_RULES);
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Unable to create rules_store directory");
        }

        File activeFile = new File(dir, FILE_ACTIVE);
        File activeMeta = new File(dir, FILE_ACTIVE_META);
        if (activeFile.isFile() && activeMeta.isFile()) {
            // Backup previous version atomically before overwriting active
            writeAtomic(new File(dir, FILE_PREV), readFileBytes(activeFile, MAX_RULES_BYTES));
            writeAtomic(new File(dir, FILE_PREV_META), readFileBytes(activeMeta, MAX_MANIFEST_BYTES));
        }

        writeAtomic(activeFile, rawBytes);
        writeAtomic(activeMeta, encodeMeta(manifest.version, actualHash).getBytes(StandardCharsets.UTF_8));

        BlocklistEngine.getInstance().swapActiveSnapshot(snap);
        return snap;
    }

    public static boolean hasPreviousSnapshot(File appFilesDir) {
        File dir = new File(appFilesDir, DIR_RULES);
        return new File(dir, FILE_PREV).isFile() && new File(dir, FILE_PREV_META).isFile();
    }

    /**
     * Rolls back to the previous downloaded snapshot atomically without stopping VPN.
     */
    public static BlocklistEngine.RuleSnapshot rollbackToPrevious(File appFilesDir) throws IOException {
        File dir = new File(appFilesDir, DIR_RULES);
        File prevFile = new File(dir, FILE_PREV);
        File prevMeta = new File(dir, FILE_PREV_META);
        if (!prevFile.isFile() || !prevMeta.isFile()) {
            throw new IOException("No previous snapshot available");
        }
        byte[] prevBytes = readFileBytes(prevFile, MAX_RULES_BYTES);
        String[] meta = decodeMeta(new String(readFileBytes(prevMeta, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8));
        String version = meta[0];
        String expectedSha = meta[1];
        if (!expectedSha.isEmpty() && !expectedSha.equalsIgnoreCase(sha256Hex(prevBytes))) {
            throw new IOException("Previous snapshot integrity check failed");
        }
        BlocklistEngine.RuleSnapshot snap = BlocklistEngine.parseSnapshot(
                new String(prevBytes, StandardCharsets.UTF_8),
                version,
                BlocklistEngine.SOURCE_MANUAL_UPDATE,
                expectedSha,
                true);

        writeAtomic(new File(dir, FILE_ACTIVE), prevBytes);
        writeAtomic(new File(dir, FILE_ACTIVE_META), encodeMeta(version, expectedSha).getBytes(StandardCharsets.UTF_8));
        // Clear previous after promoting it so repeated rollback doesn't loop identically
        //noinspection ResultOfMethodCallIgnored
        prevFile.delete();
        //noinspection ResultOfMethodCallIgnored
        prevMeta.delete();

        BlocklistEngine.getInstance().swapActiveSnapshot(snap);
        return snap;
    }

    /**
     * Resets active rules back to the built-in offline ruleset shipped inside the APK.
     */
    public static void resetToBuiltIn(File appFilesDir) {
        File dir = new File(appFilesDir, DIR_RULES);
        deleteQuietly(new File(dir, FILE_ACTIVE));
        deleteQuietly(new File(dir, FILE_ACTIVE_META));
        BlocklistEngine.getInstance().restoreBuiltInSnapshot();
    }

    /**
     * Loads persisted active snapshot on boot; if corrupted, tries previous snapshot; else returns null (built-in fallback).
     */
    public static BlocklistEngine.RuleSnapshot loadPersistedSnapshotOrNull(File appFilesDir) {
        File dir = new File(appFilesDir, DIR_RULES);
        BlocklistEngine.RuleSnapshot active = tryLoadSingleSnapshot(
                new File(dir, FILE_ACTIVE), new File(dir, FILE_ACTIVE_META));
        if (active != null) return active;
        return tryLoadSingleSnapshot(new File(dir, FILE_PREV), new File(dir, FILE_PREV_META));
    }

    private static BlocklistEngine.RuleSnapshot tryLoadSingleSnapshot(File rulesFile, File metaFile) {
        if (!rulesFile.isFile() || !metaFile.isFile()) return null;
        try {
            byte[] data = readFileBytes(rulesFile, MAX_RULES_BYTES);
            String[] meta = decodeMeta(new String(readFileBytes(metaFile, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8));
            String version = meta[0];
            String expectedSha = meta[1];
            if (expectedSha.isEmpty() || !expectedSha.equalsIgnoreCase(sha256Hex(data))) {
                return null;
            }
            return BlocklistEngine.parseSnapshot(
                    new String(data, StandardCharsets.UTF_8),
                    version,
                    BlocklistEngine.SOURCE_MANUAL_UPDATE,
                    expectedSha,
                    true);
        } catch (Throwable ignored) {
            return null;
        }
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

    private static void writeAtomic(File target, byte[] data) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            // Fallback on filesystems where renameTo fails over an existing file
            deleteQuietly(target);
            if (!tmp.renameTo(target)) {
                deleteQuietly(tmp);
                throw new IOException("Atomic rename failed for " + target.getName());
            }
        }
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

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static String encodeMeta(String version, String sha256) {
        return version + "\n" + sha256 + "\n";
    }

    private static String[] decodeMeta(String text) {
        String[] lines = text.split("\\r?\\n");
        String v = (lines.length > 0) ? lines[0].trim() : "unknown";
        String h = (lines.length > 1) ? lines[1].trim() : "";
        return new String[]{v, h};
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
