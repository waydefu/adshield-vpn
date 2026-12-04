package com.waydefu.adshield;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Pure RFC 1035 DNS parser and IPv4/IPv6 UDP packet builder for DNS-only VPN routing.
 */
public final class DnsPacket {

    public static final int PROTO_UDP = 17;
    public static final int DNS_PORT = 53;

    public static final class ParsedUdpPacket {
        public final int ipVersion; // 4 or 6
        public final byte[] srcIp;
        public final byte[] dstIp;
        public final int srcPort;
        public final int dstPort;
        public final byte[] dnsPayload;
        public final String queryDomain; // lowercase, without trailing dot; null if unparseable
        public final int qType;

        public ParsedUdpPacket(
                int ipVersion,
                byte[] srcIp,
                byte[] dstIp,
                int srcPort,
                int dstPort,
                byte[] dnsPayload,
                String queryDomain,
                int qType) {
            this.ipVersion = ipVersion;
            this.srcIp = srcIp;
            this.dstIp = dstIp;
            this.srcPort = srcPort;
            this.dstPort = dstPort;
            this.dnsPayload = dnsPayload;
            this.queryDomain = queryDomain;
            this.qType = qType;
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
        int proto = packet[9] & 0xFF;
        if (proto != PROTO_UDP) {
            return null;
        }
        int totalLen = ((packet[2] & 0xFF) << 8) | (packet[3] & 0xFF);
        int effectiveLen = Math.min(length, totalLen);
        if (effectiveLen < ihl + 8) {
            return null;
        }

        int srcPort = ((packet[ihl] & 0xFF) << 8) | (packet[ihl + 1] & 0xFF);
        int dstPort = ((packet[ihl + 2] & 0xFF) << 8) | (packet[ihl + 3] & 0xFF);
        if (dstPort != DNS_PORT) {
            return null;
        }
        int udpLen = ((packet[ihl + 4] & 0xFF) << 8) | (packet[ihl + 5] & 0xFF);
        int payloadOffset = ihl + 8;
        int payloadLen = Math.min(udpLen - 8, effectiveLen - payloadOffset);
        if (payloadLen < 12) {
            return null;
        }

        byte[] srcIp = new byte[4];
        byte[] dstIp = new byte[4];
        System.arraycopy(packet, 12, srcIp, 0, 4);
        System.arraycopy(packet, 16, dstIp, 0, 4);

        byte[] dnsPayload = new byte[payloadLen];
        System.arraycopy(packet, payloadOffset, dnsPayload, 0, payloadLen);
        // Ignore DNS response packets (QR bit == 1); only process client queries
        if ((dnsPayload[2] & 0x80) != 0) {
            return null;
        }

        QueryInfo qi = parseDnsQuestion(dnsPayload);
        return new ParsedUdpPacket(
                4,
                srcIp,
                dstIp,
                srcPort,
                dstPort,
                dnsPayload,
                qi != null ? qi.domain : null,
                qi != null ? qi.qType : 0);
    }

    private static ParsedUdpPacket parseIpv6Udp(byte[] packet, int length) {
        if (length < 48) {
            return null;
        }
        int nextHeader = packet[6] & 0xFF;
        if (nextHeader != PROTO_UDP) {
            return null;
        }
        int payloadFieldLen = ((packet[4] & 0xFF) << 8) | (packet[5] & 0xFF);
        int effectiveLen = Math.min(length, 40 + payloadFieldLen);
        if (effectiveLen < 48) {
            return null;
        }

        int srcPort = ((packet[40] & 0xFF) << 8) | (packet[41] & 0xFF);
        int dstPort = ((packet[42] & 0xFF) << 8) | (packet[43] & 0xFF);
        if (dstPort != DNS_PORT) {
            return null;
        }
        int udpLen = ((packet[44] & 0xFF) << 8) | (packet[45] & 0xFF);
        int payloadOffset = 48;
        int payloadLen = Math.min(udpLen - 8, effectiveLen - payloadOffset);
        if (payloadLen < 12) {
            return null;
        }

        byte[] srcIp = new byte[16];
        byte[] dstIp = new byte[16];
        System.arraycopy(packet, 8, srcIp, 0, 16);
        System.arraycopy(packet, 24, dstIp, 0, 16);

        byte[] dnsPayload = new byte[payloadLen];
        System.arraycopy(packet, payloadOffset, dnsPayload, 0, payloadLen);
        if ((dnsPayload[2] & 0x80) != 0) {
            return null;
        }

        QueryInfo qi = parseDnsQuestion(dnsPayload);
        return new ParsedUdpPacket(
                6,
                srcIp,
                dstIp,
                srcPort,
                dstPort,
                dnsPayload,
                qi != null ? qi.domain : null,
                qi != null ? qi.qType : 0);
    }

    public static final class QueryInfo {
        public final String domain;
        public final int qType;
        public final int questionEndOffset;

        public QueryInfo(String domain, int qType, int questionEndOffset) {
            this.domain = domain;
            this.qType = qType;
            this.questionEndOffset = questionEndOffset;
        }
    }

    /**
     * Extracts QNAME, QTYPE, and question section end offset from a raw DNS query.
     */
    public static QueryInfo parseDnsQuestion(byte[] dns) {
        if (dns == null || dns.length < 13) {
            return null;
        }
        int qdCount = ((dns[4] & 0xFF) << 8) | (dns[5] & 0xFF);
        if (qdCount < 1) {
            return null;
        }
        StringBuilder sb = new StringBuilder(64);
        int pos = 12;
        int safety = 0;
        while (pos < dns.length && safety++ < 128) {
            int labelLen = dns[pos] & 0xFF;
            if (labelLen == 0) {
                pos++;
                break;
            }
            // Reject compression pointers in the first question section
            if ((labelLen & 0xC0) != 0) {
                return null;
            }
            pos++;
            if (pos + labelLen > dns.length) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(new String(dns, pos, labelLen, StandardCharsets.US_ASCII));
            pos += labelLen;
        }
        if (pos + 4 > dns.length || sb.length() == 0) {
            return null;
        }
        int qType = ((dns[pos] & 0xFF) << 8) | (dns[pos + 1] & 0xFF);
        int questionEnd = pos + 4;
        return new QueryInfo(sb.toString().toLowerCase(Locale.US), qType, questionEnd);
    }

    /**
     * Synthesizes an immediate RFC 1035 NXDOMAIN (RCODE=3) response for a blocked query.
     * Cleanly handles A, AAAA, HTTPS (type 65), SVCB, and CNAME lookups with zero connect delay.
     */
    public static byte[] buildNxDomainResponse(byte[] query) {
        QueryInfo qi = parseDnsQuestion(query);
        int questionEnd = (qi != null) ? qi.questionEndOffset : query.length;
        if (questionEnd < 12 || questionEnd > query.length) {
            questionEnd = Math.min(query.length, 12);
        }
        byte[] resp = new byte[questionEnd];
        // Copy Transaction ID
        resp[0] = query[0];
        resp[1] = query[1];
        // Flags: QR=1, Opcode=0, AA=0, TC=0, RD=copied from query, RA=1, Z=0, RCODE=3 (NXDOMAIN)
        int rdBit = query[2] & 0x01;
        resp[2] = (byte) (0x80 | rdBit);
        resp[3] = (byte) 0x83; // RA=1, RCODE=3
        // QDCOUNT = 1 (or 0 if malformed)
        resp[4] = 0;
        resp[5] = (byte) (questionEnd > 12 ? 1 : 0);
        // ANCOUNT, NSCOUNT, ARCOUNT = 0
        resp[6] = 0;
        resp[7] = 0;
        resp[8] = 0;
        resp[9] = 0;
        resp[10] = 0;
        resp[11] = 0;
        if (questionEnd > 12) {
            System.arraycopy(query, 12, resp, 12, questionEnd - 12);
        }
        return resp;
    }

    /**
     * Builds a truncated (TC=1) response preserving Transaction ID and Question section
     * when an upstream UDP answer exceeds the TUN MTU.
     */
    public static byte[] buildTruncatedResponse(byte[] query) {
        QueryInfo qi = parseDnsQuestion(query);
        int questionEnd = (qi != null) ? qi.questionEndOffset : query.length;
        if (questionEnd < 12 || questionEnd > query.length) {
            questionEnd = Math.min(query.length, 12);
        }
        byte[] resp = new byte[questionEnd];
        resp[0] = query[0];
        resp[1] = query[1];
        int rdBit = query[2] & 0x01;
        // QR=1 (0x80), TC=1 (0x02), RD copied
        resp[2] = (byte) (0x82 | rdBit);
        resp[3] = (byte) 0x80; // RA=1, RCODE=0 (NOERROR)
        resp[4] = 0;
        resp[5] = (byte) (questionEnd > 12 ? 1 : 0);
        if (questionEnd > 12) {
            System.arraycopy(query, 12, resp, 12, questionEnd - 12);
        }
        return resp;
    }

    /**
     * Wraps a DNS response payload into a complete IPv4 or IPv6 UDP packet addressed back to the original client.
     */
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

        // IPv4 header
        out[0] = 0x45; // Version 4, IHL 5 (20 bytes)
        out[1] = 0x00; // DSCP/ECN
        out[2] = (byte) ((totalLen >> 8) & 0xFF);
        out[3] = (byte) (totalLen & 0xFF);
        out[4] = 0x00; // Identification
        out[5] = 0x00;
        out[6] = 0x40; // Don't Fragment
        out[7] = 0x00;
        out[8] = 64;   // TTL
        out[9] = PROTO_UDP;
        out[10] = 0x00;
        out[11] = 0x00;
        System.arraycopy(srcIp, 0, out, 12, 4);
        System.arraycopy(dstIp, 0, out, 16, 4);

        int ipChecksum = computeChecksum(out, 0, 20);
        out[10] = (byte) ((ipChecksum >> 8) & 0xFF);
        out[11] = (byte) (ipChecksum & 0xFF);

        // UDP header
        out[20] = (byte) ((srcPort >> 8) & 0xFF);
        out[21] = (byte) (srcPort & 0xFF);
        out[22] = (byte) ((dstPort >> 8) & 0xFF);
        out[23] = (byte) (dstPort & 0xFF);
        out[24] = (byte) ((udpLen >> 8) & 0xFF);
        out[25] = (byte) (udpLen & 0xFF);
        out[26] = 0x00;
        out[27] = 0x00;

        System.arraycopy(payload, 0, out, 28, payloadLen);

        int udpChecksum = computeIpv4UdpChecksum(srcIp, dstIp, out, 20, udpLen);
        out[26] = (byte) ((udpChecksum >> 8) & 0xFF);
        out[27] = (byte) (udpChecksum & 0xFF);

        return out;
    }

    private static byte[] buildIpv6UdpPacket(
            byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload, int payloadLen) {
        int udpLen = 8 + payloadLen;
        int totalLen = 40 + udpLen;
        byte[] out = new byte[totalLen];

        // IPv6 header (40 bytes)
        out[0] = 0x60; // Version 6
        out[1] = 0x00;
        out[2] = 0x00;
        out[3] = 0x00;
        out[4] = (byte) ((udpLen >> 8) & 0xFF);
        out[5] = (byte) (udpLen & 0xFF);
        out[6] = PROTO_UDP; // Next Header
        out[7] = 64;        // Hop Limit
        System.arraycopy(srcIp, 0, out, 8, 16);
        System.arraycopy(dstIp, 0, out, 24, 16);

        // UDP header
        out[40] = (byte) ((srcPort >> 8) & 0xFF);
        out[41] = (byte) (srcPort & 0xFF);
        out[42] = (byte) ((dstPort >> 8) & 0xFF);
        out[43] = (byte) (dstPort & 0xFF);
        out[44] = (byte) ((udpLen >> 8) & 0xFF);
        out[45] = (byte) (udpLen & 0xFF);
        out[46] = 0x00;
        out[47] = 0x00;

        System.arraycopy(payload, 0, out, 48, payloadLen);

        int udpChecksum = computeIpv6UdpChecksum(srcIp, dstIp, out, 40, udpLen);
        out[46] = (byte) ((udpChecksum >> 8) & 0xFF);
        out[47] = (byte) (udpChecksum & 0xFF);

        return out;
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

    private static int computeIpv4UdpChecksum(
            byte[] srcIp, byte[] dstIp, byte[] packet, int udpOffset, int udpLen) {
        int sum = 0;
        sum += sumBytes(srcIp, 0, 4);
        sum += sumBytes(dstIp, 0, 4);
        sum += PROTO_UDP;
        sum += udpLen;
        sum += sumBytes(packet, udpOffset, udpLen);
        int res = foldChecksum(sum);
        return res == 0 ? 0xFFFF : res;
    }

    private static int computeIpv6UdpChecksum(
            byte[] srcIp, byte[] dstIp, byte[] packet, int udpOffset, int udpLen) {
        int sum = 0;
        sum += sumBytes(srcIp, 0, 16);
        sum += sumBytes(dstIp, 0, 16);
        sum += (udpLen >>> 16) & 0xFFFF;
        sum += udpLen & 0xFFFF;
        sum += PROTO_UDP;
        sum += sumBytes(packet, udpOffset, udpLen);
        int res = foldChecksum(sum);
        return res == 0 ? 0xFFFF : res;
    }
}
