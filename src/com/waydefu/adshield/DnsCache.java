package com.waydefu.adshield;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Strictly bounded LRU DNS response cache with TTL clamping, negative-cache caps,
 * Transaction ID rewriting, and RFC 6891-safe TTL decrementing.
 */
public final class DnsCache {

    public static final int MAX_ENTRIES = 512;
    public static final int MIN_TTL_SECONDS = 5;
    public static final int MAX_POSITIVE_TTL_SECONDS = 3600;
    public static final int MAX_NEGATIVE_TTL_SECONDS = 60;

    private static final class Entry {
        final byte[] response;
        final long storedAtMs;
        final long expiresAtMs;

        Entry(byte[] response, long storedAtMs, long expiresAtMs) {
            this.response = response;
            this.storedAtMs = storedAtMs;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final LinkedHashMap<String, Entry> lru = new LinkedHashMap<String, Entry>(128, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Entry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    public static String cacheKey(String domain, int qType, int qClass, boolean rdBit) {
        return domain + ':' + qType + ':' + qClass + ':' + (rdBit ? '1' : '0');
    }

    public synchronized byte[] get(String key, byte tx0, byte tx1, long nowMs) {
        Entry e = lru.get(key);
        if (e == null) return null;
        if (nowMs >= e.expiresAtMs || nowMs < e.storedAtMs) {
            lru.remove(key);
            return null;
        }
        int elapsedSec = (int) ((nowMs - e.storedAtMs) / 1000L);
        return DnsPacket.rewriteTxIdAndDecrementTtl(e.response, tx0, tx1, elapsedSec);
    }

    /**
     * Caches valid NOERROR (RCODE=0) and NXDOMAIN (RCODE=3) non-truncated responses only.
     * Never caches SERVFAIL/REFUSED/FORMERR or truncated TC=1 packets.
     */
    public synchronized void put(String key, byte[] dnsResponse, long nowMs) {
        if (key == null || dnsResponse == null || dnsResponse.length < 12) return;
        if (DnsPacket.isTruncatedResponse(dnsResponse)) return;
        int rcode = DnsPacket.getRcode(dnsResponse);
        if (rcode != 0 && rcode != 3) return;

        int anCount = ((dnsResponse[6] & 0xFF) << 8) | (dnsResponse[7] & 0xFF);
        boolean isNegative = (rcode == 3) || (anCount == 0);
        int rawTtl = DnsPacket.extractMinTtlSeconds(dnsResponse);
        int ttlSec;
        if (rawTtl < 0) {
            ttlSec = isNegative ? 30 : 60;
        } else if (isNegative) {
            ttlSec = Math.max(MIN_TTL_SECONDS, Math.min(rawTtl, MAX_NEGATIVE_TTL_SECONDS));
        } else {
            ttlSec = Math.max(MIN_TTL_SECONDS, Math.min(rawTtl, MAX_POSITIVE_TTL_SECONDS));
        }

        byte[] copy = Arrays.copyOf(dnsResponse, dnsResponse.length);
        lru.put(key, new Entry(copy, nowMs, nowMs + ttlSec * 1000L));
    }

    public synchronized void clear() {
        lru.clear();
    }

    public synchronized int size() {
        return lru.size();
    }
}
