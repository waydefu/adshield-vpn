package com.waydefu.adshield;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Strictly bounded LRU DNS response cache honoring RFC 1035 / 2181 / 2308 / 6891 TTL semantics:
 * - Never caches TTL=0, truncated (TC=1), SERVFAIL/REFUSED/FORMERR, or negative responses without valid SOA.
 * - Never stretches short TTLs above their upstream lifetime; applies only upper caps.
 * - Rewrites Transaction ID, restores caller Question QNAME casing (0x20), and decrements TTLs skipping OPT (41).
 */
public final class DnsCache {

    public static final int MAX_ENTRIES = 512;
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
        Entry e = getValidEntryLocked(key, nowMs);
        if (e == null) return null;
        int elapsedSec = (int) ((nowMs - e.storedAtMs) / 1000L);
        return DnsPacket.rewriteTxIdAndDecrementTtl(e.response, tx0, tx1, elapsedSec);
    }

    public synchronized byte[] getForQuery(String key, byte[] originalQuery, long nowMs) {
        Entry e = getValidEntryLocked(key, nowMs);
        if (e == null) return null;
        int elapsedSec = (int) ((nowMs - e.storedAtMs) / 1000L);
        return DnsPacket.rewriteResponseForQuery(e.response, originalQuery, elapsedSec);
    }

    private Entry getValidEntryLocked(String key, long nowMs) {
        if (key == null) return null;
        Entry e = lru.get(key);
        if (e == null) return null;
        if (nowMs >= e.expiresAtMs || nowMs < e.storedAtMs) {
            lru.remove(key);
            return null;
        }
        return e;
    }

    /**
     * Caches valid NOERROR (RCODE=0) and NXDOMAIN (RCODE=3) non-truncated responses with strictly positive TTL.
     * Never stretches low TTLs and never caches negative responses lacking a valid Authority SOA record.
     */
    public synchronized void put(String key, byte[] dnsResponse, long nowMs) {
        if (key == null || dnsResponse == null || dnsResponse.length < 12) return;
        int rawTtl = DnsPacket.extractCacheTtlSeconds(dnsResponse);
        if (rawTtl <= 0) return;

        int rcode = DnsPacket.getRcode(dnsResponse);
        int anCount = ((dnsResponse[6] & 0xFF) << 8) | (dnsResponse[7] & 0xFF);
        boolean isNegative = (rcode == DnsPacket.RCODE_NXDOMAIN) || (anCount == 0);
        int cap = isNegative ? MAX_NEGATIVE_TTL_SECONDS : MAX_POSITIVE_TTL_SECONDS;
        int ttlSec = Math.min(rawTtl, cap);
        if (ttlSec <= 0) return;

        byte[] copy = Arrays.copyOf(dnsResponse, dnsResponse.length);
        lru.put(key, new Entry(copy, nowMs, nowMs + ttlSec * 1000L));
    }

    public synchronized boolean putIfEpoch(
            String key, byte[] dnsResponse, long nowMs, java.util.concurrent.atomic.AtomicLong epochRef, long expectedEpoch) {
        if (epochRef != null && epochRef.get() != expectedEpoch) {
            return false;
        }
        put(key, dnsResponse, nowMs);
        return true;
    }

    public synchronized long clearAndBumpEpoch(java.util.concurrent.atomic.AtomicLong epochRef) {
        long next = (epochRef != null) ? epochRef.incrementAndGet() : 0L;
        lru.clear();
        return next;
    }

    public synchronized void clear() {
        lru.clear();
    }

    public synchronized int size() {
        return lru.size();
    }
}
