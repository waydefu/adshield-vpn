package com.waydefu.adshield;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Pure RFC 1035 / RFC 6891 DNS parser, IPv4/IPv6 UDP packet builder, CNAME inspector,
 * TTL rewriter, and inbound TCP-53 RST builder for DNS-only VPN routing.
 */
public final class DnsPacket {

    public static final int PROTO_TCP = 6;
    public static final int PROTO_UDP = 17;
    public static final int DNS_PORT = 53;
    public static final int TYPE_CNAME = 5;
    public static final int TYPE_SOA = 6;
    public static final int TYPE_OPT = 41;
    public static final int RCODE_NOERROR = 0;
    public static final int RCODE_FORMERR = 1;
    public static final int RCODE_SERVFAIL = 2;
    public static final int RCODE_NXDOMAIN = 3;
    public static final int RCODE_NOTIMP = 4;
    public static final int RCODE_REFUSED = 5;
    public static final int MAX_NAME_JUMPS = 16;
    public static final int MAX_CNAME_HOPS = 16;

    public static final class ParsedUdpPacket {
        public final int ipVersion; // 4 or 6
        public final byte[] srcIp;
        public final byte[] dstIp;
        public final int srcPort;
        public final int dstPort;
        public final byte[] dnsPayload;
        public final String queryDomain; // lowercase, without trailing dot; null if unparseable
        public final int qType;
        public final int qClass;
        public final boolean rdBit;

        public ParsedUdpPacket(
                int ipVersion,
                byte[] srcIp,
                byte[] dstIp,
                int srcPort,
                int dstPort,
                byte[] dnsPayload,
                String queryDomain,
                int qType,
                int qClass,
                boolean rdBit) {
            this.ipVersion = ipVersion;
            this.srcIp = srcIp;
            this.dstIp = dstIp;
            this.srcPort = srcPort;
            this.dstPort = dstPort;
            this.dnsPayload = dnsPayload;
            this.queryDomain = queryDomain;
            this.qType = qType;
            this.qClass = qClass;
            this.rdBit = rdBit;
        }
    }

    public static final class QueryInfo {
        public final String domain;
        public final int qType;
        public final int qClass;
        public final int questionEndOffset;

        public QueryInfo(String domain, int qType, int qClass, int questionEndOffset) {
            this.domain = domain;
            this.qType = qType;
            this.qClass = qClass;
            this.questionEndOffset = questionEndOffset;
        }
    }

    private DnsPacket() {}

    /**
     * Parses an incoming IPv4 or IPv6 packet from the TUN interface.
     * Returns null if not a valid UDP DNS query targeting port 53.
     */
    public static ParsedUdpPacket parseIncomingDns(byte[] packet, int length) {
        if (packet == null || length < 28) {
            return null;
        }
        int version = (packet[0] >> 4) & 0x0F;
        if (version == 4) {
            return parseIpv4Udp(packet, length);
        } else if (version == 6) {
            return parseIpv6Udp(packet, length);
        }
        return null;
    }

    private static ParsedUdpPacket parseIpv4Udp(byte[] packet, int length) {
        int ihl = (packet[0] & 0x0F) * 4;
        if (ihl < 20 || length < ihl + 8) {
            return null;
        }
        if ((packet[9] & 0xFF) != PROTO_UDP) {
            return null;
        }
        // Reject fragmented IPv4 packets (MF=1 or non-zero fragment offset)
        if ((u16(packet, 6) & 0x3FFF) != 0) {
            return null;
        }
        int totalLen = u16(packet, 2);
        if (totalLen < ihl + 8 || totalLen > length) {
            return null;
        }
        int srcPort = u16(packet, ihl);
        int dstPort = u16(packet, ihl + 2);
        if (dstPort != DNS_PORT) {
            return null;
        }
        int udpLen = u16(packet, ihl + 4);
        int payloadOffset = ihl + 8;
        if (udpLen < 8 || ihl + udpLen > totalLen) {
            return null;
        }
        int payloadLen = udpLen - 8;
        if (payloadLen < 12) {
            return null;
        }

        byte[] srcIp = Arrays.copyOfRange(packet, 12, 16);
        byte[] dstIp = Arrays.copyOfRange(packet, 16, 20);
        byte[] dnsPayload = Arrays.copyOfRange(packet, payloadOffset, payloadOffset + payloadLen);
        if ((dnsPayload[2] & 0x80) != 0) {
            return null;
        }
        boolean rd = (dnsPayload[2] & 0x01) != 0;
        QueryInfo qi = parseDnsQuestion(dnsPayload);
        return new ParsedUdpPacket(
                4, srcIp, dstIp, srcPort, dstPort, dnsPayload,
                qi != null ? qi.domain : null,
                qi != null ? qi.qType : 0,
                qi != null ? qi.qClass : 1,
                rd);
    }

    /**
     * Walks bounded IPv6 extension headers (RFC 8200: Hop-by-Hop 0, Routing 43, Fragment 44 if unfragmented,
     * Destination Options 60; max 8 headers) and returns the transport header offset if nextHeader matches targetProto.
     */
    private static int findIpv6TransportOffset(byte[] packet, int effectiveLen, int targetProto) {
        if (effectiveLen < 40) return -1;
        int nextHdr = packet[6] & 0xFF;
        int off = 40;
        for (int depth = 0; depth < 8; depth++) {
            if (nextHdr == targetProto) {
                return off;
            }
            if (nextHdr == 0 || nextHdr == 43 || nextHdr == 60) {
                if (off + 2 > effectiveLen) return -1;
                int nh = packet[off] & 0xFF;
                int extLen = ((packet[off + 1] & 0xFF) + 1) * 8;
                if (off + extLen > effectiveLen) return -1;
                off += extLen;
                nextHdr = nh;
            } else if (nextHdr == 44) {
                // Fragment header is fixed 8 bytes; accept only atomic unfragmented packets (offset=0, M=0)
                if (off + 8 > effectiveLen) return -1;
                int fragField = u16(packet, off + 2);
                if ((fragField & 0xFFF9) != 0) return -1;
                nextHdr = packet[off] & 0xFF;
                off += 8;
            } else {
                return -1;
            }
        }
        return -1;
    }

    private static ParsedUdpPacket parseIpv6Udp(byte[] packet, int length) {
        if (length < 48) {
            return null;
        }
        int payloadFieldLen = u16(packet, 4);
        int effectiveLen = 40 + payloadFieldLen;
        if (effectiveLen > length || effectiveLen < 48) {
            return null;
        }
        int udpOff = findIpv6TransportOffset(packet, effectiveLen, PROTO_UDP);
        if (udpOff < 40 || udpOff + 8 > effectiveLen) {
            return null;
        }
        int srcPort = u16(packet, udpOff);
        int dstPort = u16(packet, udpOff + 2);
        if (dstPort != DNS_PORT) {
            return null;
        }
        int udpLen = u16(packet, udpOff + 4);
        int payloadOffset = udpOff + 8;
        if (udpLen < 8 || udpOff + udpLen > effectiveLen) {
            return null;
        }
        int payloadLen = udpLen - 8;
        if (payloadLen < 12) {
            return null;
        }

        byte[] srcIp = Arrays.copyOfRange(packet, 8, 24);
        byte[] dstIp = Arrays.copyOfRange(packet, 24, 40);
        byte[] dnsPayload = Arrays.copyOfRange(packet, payloadOffset, payloadOffset + payloadLen);
        if ((dnsPayload[2] & 0x80) != 0) {
            return null;
        }
        boolean rd = (dnsPayload[2] & 0x01) != 0;
        QueryInfo qi = parseDnsQuestion(dnsPayload);
        return new ParsedUdpPacket(
                6, srcIp, dstIp, srcPort, dstPort, dnsPayload,
                qi != null ? qi.domain : null,
                qi != null ? qi.qType : 0,
                qi != null ? qi.qClass : 1,
                rd);
    }

    /**
     * If packet is an inbound IPv4/IPv6 TCP SYN targeting port 53, synthesizes a minimal TCP RST+ACK
     * so clients fail fast instead of hanging on SYN timeout (inbound TUN TCP is unsupported by design).
     */
    public static byte[] buildTcpResetIfSynToDns(byte[] packet, int length) {
        if (packet == null || length < 40) return null;
        int version = (packet[0] >> 4) & 0x0F;
        if (version == 4) {
            int ihl = (packet[0] & 0x0F) * 4;
            if (ihl < 20 || length < ihl + 20 || (packet[9] & 0xFF) != PROTO_TCP) return null;
            if ((u16(packet, 6) & 0x3FFF) != 0) return null;
            int totalLen = u16(packet, 2);
            if (totalLen < ihl + 20 || totalLen > length) return null;
            int srcPort = u16(packet, ihl);
            int dstPort = u16(packet, ihl + 2);
            int flags = packet[ihl + 13] & 0xFF;
            if (dstPort != DNS_PORT || (flags & 0x02) == 0 || (flags & 0x04) != 0) return null;
            long seq = u32(packet, ihl + 4);
            byte[] srcIp = Arrays.copyOfRange(packet, 12, 16);
            byte[] dstIp = Arrays.copyOfRange(packet, 16, 20);
            return buildIpv4TcpRst(dstIp, srcIp, dstPort, srcPort, seq + 1L);
        } else if (version == 6) {
            if (length < 60) return null;
            int effectiveLen = 40 + u16(packet, 4);
            if (effectiveLen > length || effectiveLen < 60) return null;
            int tcpOff = findIpv6TransportOffset(packet, effectiveLen, PROTO_TCP);
            if (tcpOff < 40 || tcpOff + 20 > effectiveLen) return null;
            int srcPort = u16(packet, tcpOff);
            int dstPort = u16(packet, tcpOff + 2);
            int flags = packet[tcpOff + 13] & 0xFF;
            if (dstPort != DNS_PORT || (flags & 0x02) == 0 || (flags & 0x04) != 0) return null;
            long seq = u32(packet, tcpOff + 4);
            byte[] srcIp = Arrays.copyOfRange(packet, 8, 24);
            byte[] dstIp = Arrays.copyOfRange(packet, 24, 40);
            return buildIpv6TcpRst(dstIp, srcIp, dstPort, srcPort, seq + 1L);
        }
        return null;
    }

    public static QueryInfo parseDnsQuestion(byte[] dns) {
        if (dns == null || dns.length < 13) return null;
        if (u16(dns, 4) < 1) return null;
        int[] endPos = new int[1];
        String name = decodeDnsName(dns, 12, endPos, false);
        int pos = endPos[0];
        if (name == null || name.isEmpty() || pos + 4 > dns.length) return null;
        int qType = u16(dns, pos);
        int qClass = u16(dns, pos + 2);
        return new QueryInfo(name, qType, qClass, pos + 4);
    }

    /**
     * Safe RFC 1035 domain name decoder with strict jump limit and bounds checks (immune to pointer loops).
     */
    public static String decodeDnsName(byte[] dns, int startOffset, int[] endPosOut, boolean allowCompression) {
        if (dns == null || startOffset < 0 || startOffset >= dns.length) return null;
        StringBuilder sb = new StringBuilder(64);
        int pos = startOffset;
        int endPos = -1;
        int jumps = 0;
        int labels = 0;
        while (pos < dns.length && labels++ < 128) {
            int len = dns[pos] & 0xFF;
            if (len == 0) {
                if (endPos < 0) endPos = pos + 1;
                break;
            }
            if ((len & 0xC0) == 0xC0) {
                if (!allowCompression || pos + 1 >= dns.length || ++jumps > MAX_NAME_JUMPS) {
                    return null;
                }
                int ptr = ((len & 0x3F) << 8) | (dns[pos + 1] & 0xFF);
                if (ptr >= dns.length || ptr == pos) return null;
                if (endPos < 0) endPos = pos + 2;
                pos = ptr;
                continue;
            }
            if ((len & 0xC0) != 0) return null; // reserved label type
            pos++;
            if (pos + len > dns.length) return null;
            if (sb.length() > 0) sb.append('.');
            if (sb.length() + len > 253) return null;
            sb.append(new String(dns, pos, len, StandardCharsets.US_ASCII));
            pos += len;
        }
        if (endPos < 0) return null;
        if (endPosOut != null && endPosOut.length > 0) {
            endPosOut[0] = endPos;
        }
        return sb.toString().toLowerCase(Locale.US);
    }

    public static boolean isTruncatedResponse(byte[] dns) {
        return dns != null && dns.length >= 12 && (dns[2] & 0x02) != 0;
    }

    public static int getRcode(byte[] dns) {
        return (dns != null && dns.length >= 12) ? (dns[3] & 0x0F) : -1;
    }

    public static boolean isErrorRcode(byte[] dns) {
        int rcode = getRcode(dns);
        return rcode != RCODE_NOERROR && rcode != RCODE_NXDOMAIN;
    }

    /**
     * Builds a safe cache & in-flight coalescing key that isolates RD, CD, AD, and EDNS0 (DO bit & UDP size).
     * Returns null when the query carries unknown EDNS options (e.g. ECS/COOKIE), non-zero Opcode,
     * multiple questions, non-empty answer/authority, or non-OPT additional records (e.g. TSIG),
     * forcing the caller to bypass cache and coalescing safely.
     */
    public static String extractQueryCacheKey(byte[] dnsQuery) {
        if (dnsQuery == null || dnsQuery.length < 13) return null;
        if ((dnsQuery[2] & 0x80) != 0) return null; // must be query (QR=0)
        if ((dnsQuery[2] & 0x78) != 0) return null; // only standard QUERY (Opcode=0)
        if (u16(dnsQuery, 4) != 1 || u16(dnsQuery, 6) != 0 || u16(dnsQuery, 8) != 0) return null;
        int arCount = u16(dnsQuery, 10);
        if (arCount > 1) return null;

        QueryInfo qi = parseDnsQuestion(dnsQuery);
        if (qi == null) return null;

        String ednsTag;
        if (arCount == 0) {
            if (qi.questionEndOffset != dnsQuery.length) return null;
            ednsTag = "0";
        } else {
            int pos = qi.questionEndOffset;
            // RFC 6891 OPT pseudo-RR: root name (0x00), TYPE=41, UDP size (2), extRcode (1), ver=0 (1), Z (2), rdlen=0 (2)
            if (pos + 11 != dnsQuery.length) return null;
            if (dnsQuery[pos] != 0) return null;
            if (u16(dnsQuery, pos + 1) != TYPE_OPT) return null;
            int udpSize = u16(dnsQuery, pos + 3);
            int ednsVer = dnsQuery[pos + 6] & 0xFF;
            int zFlags = u16(dnsQuery, pos + 7);
            int rdLen = u16(dnsQuery, pos + 9);
            // Unknown EDNS version, non-zero unknown Z bits, or any EDNS option (ECS/COOKIE/etc.) -> skip cache/coalesce
            if (ednsVer != 0 || (zFlags & 0x7FFF) != 0 || rdLen != 0) return null;
            boolean doBit = (zFlags & 0x8000) != 0;
            ednsTag = (doBit ? "e1_" : "e0_") + udpSize;
        }

        boolean rd = (dnsQuery[2] & 0x01) != 0;
        boolean ad = (dnsQuery[3] & 0x20) != 0;
        boolean cd = (dnsQuery[3] & 0x10) != 0;
        return qi.domain + ':' + qi.qType + ':' + qi.qClass + ':'
                + (rd ? '1' : '0') + (cd ? '1' : '0') + (ad ? '1' : '0') + ':' + ednsTag;
    }

    /**
     * Validates an upstream DNS response against the original query (RFC 1035 / 5452 / 7766 / 7858 / 8484):
     * TXID, QR=1, matching Opcode, matching Question (case-insensitive QNAME, exact QTYPE/QCLASS),
     * and complete well-formed RR boundaries (when not truncated).
     */
    public static boolean validateResponseMatchesQuery(byte[] query, byte[] response) {
        if (query == null || query.length < 12 || response == null || response.length < 12) return false;
        if (response[0] != query[0] || response[1] != query[1]) return false;
        if ((response[2] & 0x80) == 0) return false; // QR must be 1
        if ((response[2] & 0x78) != (query[2] & 0x78)) return false; // Opcode must match

        int qQd = u16(query, 4);
        int rQd = u16(response, 4);
        int rAn = u16(response, 6);
        int rNs = u16(response, 8);
        int rAr = u16(response, 10);
        int rcode = response[3] & 0x0F;

        int pos = 12;
        if (qQd == 1) {
            QueryInfo qInfo = parseDnsQuestion(query);
            if (qInfo == null) return false;
            if (rQd == 1) {
                int[] endPos = new int[1];
                String rName = decodeDnsName(response, 12, endPos, true);
                int qEnd = endPos[0];
                if (rName == null || rName.isEmpty() || qEnd + 4 > response.length) return false;
                int rType = u16(response, qEnd);
                int rClass = u16(response, qEnd + 2);
                if (!qInfo.domain.equals(rName) || qInfo.qType != rType || qInfo.qClass != rClass) {
                    return false;
                }
                pos = qEnd + 4;
            } else if (rQd == 0 && (rcode == RCODE_FORMERR || rcode == RCODE_SERVFAIL
                    || rcode == RCODE_NOTIMP || rcode == RCODE_REFUSED) && rAn == 0 && rNs == 0) {
                pos = 12;
            } else {
                return false;
            }
        } else {
            if (rQd != qQd) return false;
            pos = skipQuestions(response, 12, rQd);
            if (pos < 0) return false;
        }

        if (isTruncatedResponse(response)) {
            return true;
        }
        return validateAllResourceRecords(response, pos, rAn + rNs + rAr);
    }

    private static boolean validateAllResourceRecords(byte[] dns, int startPos, int rrCount) {
        int pos = startPos;
        int[] nextPos = new int[1];
        for (int i = 0; i < rrCount; i++) {
            if (pos >= dns.length) return false;
            if (decodeDnsName(dns, pos, nextPos, true) == null) return false;
            pos = nextPos[0];
            if (pos + 10 > dns.length) return false;
            int rdLen = u16(dns, pos + 8);
            pos += 10 + rdLen;
            if (pos > dns.length) return false;
        }
        return true;
    }

    /**
     * Computes the RFC 1035 / RFC 2181 / RFC 2308 cacheable TTL in seconds for a validated DNS response.
     * Returns 0 if the response MUST NOT be cached (TTL=0, truncated, error RCODE, malformed,
     * or negative response lacking a valid Authority SOA record with positive TTL/MINIMUM).
     */
    public static int extractCacheTtlSeconds(byte[] dns) {
        if (dns == null || dns.length < 12 || isTruncatedResponse(dns)) return 0;
        int rcode = getRcode(dns);
        if (rcode != RCODE_NOERROR && rcode != RCODE_NXDOMAIN) return 0;

        int qdCount = u16(dns, 4);
        int anCount = u16(dns, 6);
        int nsCount = u16(dns, 8);
        int arCount = u16(dns, 10);
        int pos = skipQuestions(dns, 12, qdCount);
        if (pos < 0 || !validateAllResourceRecords(dns, pos, anCount + nsCount + arCount)) return 0;

        int[] nextPos = new int[1];
        boolean isNegative = (rcode == RCODE_NXDOMAIN) || (anCount == 0);
        if (!isNegative) {
            long minTtl = Long.MAX_VALUE;
            for (int i = 0; i < anCount; i++) {
                if (decodeDnsName(dns, pos, nextPos, true) == null) return 0;
                pos = nextPos[0];
                int rrType = u16(dns, pos);
                long ttl = u32(dns, pos + 4);
                int rdLen = u16(dns, pos + 8);
                if (rrType != TYPE_OPT && ttl < minTtl) {
                    minTtl = ttl;
                }
                pos += 10 + rdLen;
            }
            if (minTtl == Long.MAX_VALUE || minTtl <= 0L) return 0;
            return (int) Math.min(minTtl, Integer.MAX_VALUE);
        }

        // RFC 2308 §5: Negative cache TTL = min(SOA RR TTL, SOA RDATA MINIMUM, any CNAME Answer TTL).
        long minAnswerTtl = Long.MAX_VALUE;
        for (int i = 0; i < anCount; i++) {
            if (decodeDnsName(dns, pos, nextPos, true) == null) return 0;
            pos = nextPos[0];
            int rrType = u16(dns, pos);
            long rrTtl = u32(dns, pos + 4);
            int rdLen = u16(dns, pos + 8);
            if (rrType != TYPE_OPT && rrTtl < minAnswerTtl) {
                minAnswerTtl = rrTtl;
            }
            pos += 10 + rdLen;
        }

        // No valid SOA in Authority -> do not cache negative response.
        long minNegTtl = Long.MAX_VALUE;
        for (int i = 0; i < nsCount; i++) {
            if (decodeDnsName(dns, pos, nextPos, true) == null) return 0;
            pos = nextPos[0];
            int rrType = u16(dns, pos);
            long rrTtl = u32(dns, pos + 4);
            int rdLen = u16(dns, pos + 8);
            int rdataPos = pos + 10;
            int rdataEnd = rdataPos + rdLen;
            if (rrType == TYPE_SOA) {
                long soaMin = parseSoaMinimum(dns, rdataPos, rdataEnd);
                if (soaMin >= 0L) {
                    long effective = Math.min(rrTtl, soaMin);
                    if (effective < minNegTtl) {
                        minNegTtl = effective;
                    }
                }
            }
            pos = rdataEnd;
        }
        if (minNegTtl == Long.MAX_VALUE) return 0;
        long finalNegTtl = Math.min(minNegTtl, minAnswerTtl);
        if (finalNegTtl <= 0L) return 0;
        return (int) Math.min(finalNegTtl, Integer.MAX_VALUE);
    }

    private static long parseSoaMinimum(byte[] dns, int rdataPos, int rdataEnd) {
        int[] endOut = new int[1];
        if (decodeDnsName(dns, rdataPos, endOut, true) == null || endOut[0] > rdataEnd) return -1L;
        if (decodeDnsName(dns, endOut[0], endOut, true) == null) return -1L;
        int fixedPos = endOut[0];
        if (fixedPos + 20 != rdataEnd) return -1L;
        return u32(dns, fixedPos + 16);
    }

    /**
     * Extracts up to MAX_CNAME_HOPS CNAME target hostnames from the Answer section of a DNS response.
     * Compression-loop and bounds safe.
     */
    public static List<String> extractCnameTargets(byte[] dns) {
        if (dns == null || dns.length < 12) return Collections.emptyList();
        int qdCount = u16(dns, 4);
        int anCount = u16(dns, 6);
        if (anCount <= 0) return Collections.emptyList();
        int pos = skipQuestions(dns, 12, qdCount);
        if (pos < 0) return Collections.emptyList();

        List<String> targets = null;
        int[] nextPos = new int[1];
        for (int i = 0; i < anCount && pos < dns.length; i++) {
            String rrName = decodeDnsName(dns, pos, nextPos, true);
            if (rrName == null) break;
            pos = nextPos[0];
            if (pos + 10 > dns.length) break;
            int rrType = u16(dns, pos);
            int rdLen = u16(dns, pos + 8);
            int rdataPos = pos + 10;
            if (rdataPos + rdLen > dns.length) break;
            if (rrType == TYPE_CNAME) {
                String target = decodeDnsName(dns, rdataPos, null, true);
                if (target != null && !target.isEmpty()) {
                    if (targets == null) targets = new ArrayList<>(4);
                    targets.add(target);
                    if (targets.size() >= MAX_CNAME_HOPS) break;
                }
            }
            pos = rdataPos + rdLen;
        }
        return (targets != null) ? targets : Collections.emptyList();
    }

    /**
     * Returns minimum RR TTL across Answer & Authority sections (skipping OPT type 41), or -1 if none.
     */
    public static int extractMinTtlSeconds(byte[] dns) {
        if (dns == null || dns.length < 12) return -1;
        int qdCount = u16(dns, 4);
        int anCount = u16(dns, 6);
        int nsCount = u16(dns, 8);
        int pos = skipQuestions(dns, 12, qdCount);
        if (pos < 0) return -1;

        long minTtl = Long.MAX_VALUE;
        int[] nextPos = new int[1];
        int totalRrs = anCount + nsCount;
        for (int i = 0; i < totalRrs && pos < dns.length; i++) {
            if (decodeDnsName(dns, pos, nextPos, true) == null) break;
            pos = nextPos[0];
            if (pos + 10 > dns.length) break;
            int rrType = u16(dns, pos);
            long ttl = u32(dns, pos + 4);
            int rdLen = u16(dns, pos + 8);
            if (pos + 10 + rdLen > dns.length) break;
            if (rrType != TYPE_OPT && ttl < minTtl) {
                minTtl = ttl;
            }
            pos += 10 + rdLen;
        }
        if (minTtl == Long.MAX_VALUE) return -1;
        return (int) Math.min(minTtl, Integer.MAX_VALUE);
    }

    /**
     * Clones a cached or coalesced DNS response, rewrites Transaction ID, restores the caller's original
     * Question QNAME wire casing (RFC 5452 / 0x20 compatibility), and decrements TTLs across
     * Answer/Authority/Additional RRs (never modifying EDNS OPT type 41 per RFC 6891).
     */
    public static byte[] rewriteResponseForQuery(byte[] cached, byte[] originalQuery, int elapsedSec) {
        byte tx0 = (originalQuery != null && originalQuery.length >= 2) ? originalQuery[0] : cached[0];
        byte tx1 = (originalQuery != null && originalQuery.length >= 2) ? originalQuery[1] : cached[1];
        byte[] copy = rewriteTxIdAndDecrementTtl(cached, tx0, tx1, elapsedSec);
        if (originalQuery != null && originalQuery.length >= 17 && copy.length >= 17
                && u16(originalQuery, 4) == 1 && u16(copy, 4) == 1) {
            QueryInfo qOrig = parseDnsQuestion(originalQuery);
            QueryInfo qCopy = parseDnsQuestion(copy);
            if (qOrig != null && qCopy != null
                    && qOrig.questionEndOffset == qCopy.questionEndOffset
                    && qOrig.domain.equals(qCopy.domain)
                    && qOrig.qType == qCopy.qType && qOrig.qClass == qCopy.qClass) {
                System.arraycopy(originalQuery, 12, copy, 12, qOrig.questionEndOffset - 12);
            }
        }
        return copy;
    }

    /**
     * Clones a cached DNS response, sets Transaction ID, and decrements TTLs across Answer/Authority/Additional RRs
     * (never modifying EDNS OPT type 41 pseudo-RR TTL field per RFC 6891).
     */
    public static byte[] rewriteTxIdAndDecrementTtl(byte[] cached, byte tx0, byte tx1, int elapsedSec) {
        byte[] copy = Arrays.copyOf(cached, cached.length);
        copy[0] = tx0;
        copy[1] = tx1;
        if (elapsedSec <= 0 || copy.length < 12) return copy;

        int qdCount = u16(copy, 4);
        int totalRrs = u16(copy, 6) + u16(copy, 8) + u16(copy, 10);
        int pos = skipQuestions(copy, 12, qdCount);
        if (pos < 0) return copy;

        int[] nextPos = new int[1];
        for (int i = 0; i < totalRrs && pos < copy.length; i++) {
            if (decodeDnsName(copy, pos, nextPos, true) == null) break;
            pos = nextPos[0];
            if (pos + 10 > copy.length) break;
            int rrType = u16(copy, pos);
            int rdLen = u16(copy, pos + 8);
            if (pos + 10 + rdLen > copy.length) break;
            if (rrType != TYPE_OPT) {
                long ttl = u32(copy, pos + 4);
                long updated = Math.max(0L, ttl - elapsedSec);
                writeU32(copy, pos + 4, updated);
            }
            pos += 10 + rdLen;
        }
        return copy;
    }

    private static int skipQuestions(byte[] dns, int startPos, int qdCount) {
        int pos = startPos;
        int[] nextPos = new int[1];
        for (int i = 0; i < qdCount; i++) {
            if (decodeDnsName(dns, pos, nextPos, true) == null) return -1;
            pos = nextPos[0] + 4;
            if (pos > dns.length) return -1;
        }
        return pos;
    }

    public static byte[] buildNxDomainResponse(byte[] query) {
        return buildHeaderAndQuestionResponse(query, 0x80, 0x80 | RCODE_NXDOMAIN);
    }

    public static byte[] buildServFailResponse(byte[] query) {
        return buildHeaderAndQuestionResponse(query, 0x80, 0x80 | RCODE_SERVFAIL);
    }

    public static byte[] buildTruncatedResponse(byte[] query) {
        return buildHeaderAndQuestionResponse(query, 0x82, 0x80);
    }

    private static byte[] buildHeaderAndQuestionResponse(byte[] query, int flags2Mask, int flags3) {
        QueryInfo qi = parseDnsQuestion(query);
        int questionEnd = (qi != null) ? qi.questionEndOffset : query.length;
        if (questionEnd < 12 || questionEnd > query.length) {
            questionEnd = Math.min(query.length, 12);
        }
        byte[] resp = new byte[questionEnd];
        resp[0] = query[0];
        resp[1] = query[1];
        int opAndRd = query[2] & 0x79; // preserve Opcode and RD
        resp[2] = (byte) (flags2Mask | opAndRd);
        resp[3] = (byte) flags3;
        resp[4] = 0;
        resp[5] = (byte) (questionEnd > 12 ? 1 : 0);
        if (questionEnd > 12) {
            System.arraycopy(query, 12, resp, 12, questionEnd - 12);
        }
        return resp;
    }

    public static byte[] buildUdpResponsePacket(ParsedUdpPacket req, byte[] dnsResponse, int respLen) {
        if (req.ipVersion == 4) {
            return buildIpv4UdpPacket(req.dstIp, req.srcIp, req.dstPort, req.srcPort, dnsResponse, respLen);
        } else {
            return buildIpv6UdpPacket(req.dstIp, req.srcIp, req.dstPort, req.srcPort, dnsResponse, respLen);
        }
    }

    private static byte[] buildIpv4UdpPacket(
            byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload, int payloadLen) {
        int udpLen = 8 + payloadLen;
        int totalLen = 20 + udpLen;
        byte[] out = new byte[totalLen];
        out[0] = 0x45;
        writeU16(out, 2, totalLen);
        out[6] = 0x40;
        out[8] = 64;
        out[9] = PROTO_UDP;
        System.arraycopy(srcIp, 0, out, 12, 4);
        System.arraycopy(dstIp, 0, out, 16, 4);
        writeU16(out, 10, computeChecksum(out, 0, 20));

        writeU16(out, 20, srcPort);
        writeU16(out, 22, dstPort);
        writeU16(out, 24, udpLen);
        System.arraycopy(payload, 0, out, 28, payloadLen);
        writeU16(out, 26, computeIpv4TransportChecksum(srcIp, dstIp, PROTO_UDP, out, 20, udpLen, true));
        return out;
    }

    private static byte[] buildIpv6UdpPacket(
            byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload, int payloadLen) {
        int udpLen = 8 + payloadLen;
        byte[] out = new byte[40 + udpLen];
        out[0] = 0x60;
        writeU16(out, 4, udpLen);
        out[6] = PROTO_UDP;
        out[7] = 64;
        System.arraycopy(srcIp, 0, out, 8, 16);
        System.arraycopy(dstIp, 0, out, 24, 16);

        writeU16(out, 40, srcPort);
        writeU16(out, 42, dstPort);
        writeU16(out, 44, udpLen);
        System.arraycopy(payload, 0, out, 48, payloadLen);
        writeU16(out, 46, computeIpv6TransportChecksum(srcIp, dstIp, PROTO_UDP, out, 40, udpLen, true));
        return out;
    }

    private static byte[] buildIpv4TcpRst(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, long ackNum) {
        byte[] out = new byte[40];
        out[0] = 0x45;
        writeU16(out, 2, 40);
        out[6] = 0x40;
        out[8] = 64;
        out[9] = PROTO_TCP;
        System.arraycopy(srcIp, 0, out, 12, 4);
        System.arraycopy(dstIp, 0, out, 16, 4);
        writeU16(out, 10, computeChecksum(out, 0, 20));

        writeU16(out, 20, srcPort);
        writeU16(out, 22, dstPort);
        writeU32(out, 24, 0L);
        writeU32(out, 28, ackNum);
        out[32] = 0x50; // data offset = 5 (20 bytes)
        out[33] = 0x14; // RST | ACK
        writeU16(out, 36, computeIpv4TransportChecksum(srcIp, dstIp, PROTO_TCP, out, 20, 20, false));
        return out;
    }

    private static byte[] buildIpv6TcpRst(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, long ackNum) {
        byte[] out = new byte[60];
        out[0] = 0x60;
        writeU16(out, 4, 20);
        out[6] = PROTO_TCP;
        out[7] = 64;
        System.arraycopy(srcIp, 0, out, 8, 16);
        System.arraycopy(dstIp, 0, out, 24, 16);

        writeU16(out, 40, srcPort);
        writeU16(out, 42, dstPort);
        writeU32(out, 44, 0L);
        writeU32(out, 48, ackNum);
        out[52] = 0x50;
        out[53] = 0x14; // RST | ACK
        writeU16(out, 56, computeIpv6TransportChecksum(srcIp, dstIp, PROTO_TCP, out, 40, 20, false));
        return out;
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static long u32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24)
                | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8)
                | (long) (b[off + 3] & 0xFF);
    }

    private static void writeU16(byte[] b, int off, int val) {
        b[off] = (byte) ((val >> 8) & 0xFF);
        b[off + 1] = (byte) (val & 0xFF);
    }

    private static void writeU32(byte[] b, int off, long val) {
        b[off] = (byte) ((val >>> 24) & 0xFF);
        b[off + 1] = (byte) ((val >>> 16) & 0xFF);
        b[off + 2] = (byte) ((val >>> 8) & 0xFF);
        b[off + 3] = (byte) (val & 0xFF);
    }

    private static int sumBytes(byte[] data, int offset, int length) {
        int sum = 0;
        int i = offset;
        int end = offset + length;
        while (i + 1 < end) {
            sum += ((data[i] & 0xFF) << 8) | (data[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) {
            sum += (data[i] & 0xFF) << 8;
        }
        return sum;
    }

    private static int foldChecksum(int sum) {
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFF) + (sum >>> 16);
        }
        return (~sum) & 0xFFFF;
    }

    public static int computeChecksum(byte[] data, int offset, int length) {
        return foldChecksum(sumBytes(data, offset, length));
    }

    private static int computeIpv4TransportChecksum(
            byte[] srcIp, byte[] dstIp, int proto, byte[] packet, int off, int len, boolean udpZeroFix) {
        int sum = sumBytes(srcIp, 0, 4) + sumBytes(dstIp, 0, 4) + proto + len + sumBytes(packet, off, len);
        int res = foldChecksum(sum);
        return (udpZeroFix && res == 0) ? 0xFFFF : res;
    }

    private static int computeIpv6TransportChecksum(
            byte[] srcIp, byte[] dstIp, int proto, byte[] packet, int off, int len, boolean udpZeroFix) {
        int sum = sumBytes(srcIp, 0, 16) + sumBytes(dstIp, 0, 16)
                + ((len >>> 16) & 0xFFFF) + (len & 0xFFFF) + proto + sumBytes(packet, off, len);
        int res = foldChecksum(sum);
        return (udpZeroFix && res == 0) ? 0xFFFF : res;
    }
}
