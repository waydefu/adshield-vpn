import com.waydefu.adshield.DnsPacket;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Pure JVM unit tests for DnsPacket IPv4/IPv6 parsing, NXDOMAIN synthesis, and checksums.
 */
public final class DnsPacketTest {

    private static byte[] buildDnsQuery(int txId, String domain, int qType) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write((txId >> 8) & 0xFF);
        baos.write(txId & 0xFF);
        baos.write(0x01); // RD=1
        baos.write(0x00);
        baos.write(0x00); baos.write(0x01); // QDCOUNT=1
        baos.write(0x00); baos.write(0x00);
        baos.write(0x00); baos.write(0x00);
        baos.write(0x00); baos.write(0x00);
        for (String label : domain.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.US_ASCII);
            baos.write(b.length);
            baos.write(b, 0, b.length);
        }
        baos.write(0);
        baos.write((qType >> 8) & 0xFF);
        baos.write(qType & 0xFF);
        baos.write(0x00); baos.write(0x01); // IN
        return baos.toByteArray();
    }

    private static byte[] wrapIpv4Udp(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        int totalLen = 20 + udpLen;
        byte[] pkt = new byte[totalLen];
        pkt[0] = 0x45;
        pkt[2] = (byte) (totalLen >> 8);
        pkt[3] = (byte) totalLen;
        pkt[8] = 64;
        pkt[9] = 17;
        System.arraycopy(srcIp, 0, pkt, 12, 4);
        System.arraycopy(dstIp, 0, pkt, 16, 4);
        int cs = DnsPacket.computeChecksum(pkt, 0, 20);
        pkt[10] = (byte) (cs >> 8);
        pkt[11] = (byte) cs;
        pkt[20] = (byte) (srcPort >> 8);
        pkt[21] = (byte) srcPort;
        pkt[22] = (byte) (dstPort >> 8);
        pkt[23] = (byte) dstPort;
        pkt[24] = (byte) (udpLen >> 8);
        pkt[25] = (byte) udpLen;
        System.arraycopy(payload, 0, pkt, 28, payload.length);
        return pkt;
    }

    private static byte[] wrapIpv6Udp(byte[] srcIp, byte[] dstIp, int srcPort, int dstPort, byte[] payload) {
        int udpLen = 8 + payload.length;
        byte[] pkt = new byte[40 + udpLen];
        pkt[0] = 0x60;
        pkt[4] = (byte) (udpLen >> 8);
        pkt[5] = (byte) udpLen;
        pkt[6] = 17;
        pkt[7] = 64;
        System.arraycopy(srcIp, 0, pkt, 8, 16);
        System.arraycopy(dstIp, 0, pkt, 24, 16);
        pkt[40] = (byte) (srcPort >> 8);
        pkt[41] = (byte) srcPort;
        pkt[42] = (byte) (dstPort >> 8);
        pkt[43] = (byte) dstPort;
        pkt[44] = (byte) (udpLen >> 8);
        pkt[45] = (byte) udpLen;
        System.arraycopy(payload, 0, pkt, 48, payload.length);
        return pkt;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) {
        // 1. IPv4 UDP DNS query + NXDOMAIN + checksum verification
        byte[] dnsQ = buildDnsQuery(0xABCD, "googleads.g.doubleclick.net", 1);
        byte[] src4 = new byte[]{10, 111, (byte) 222, 1};
        byte[] dst4 = new byte[]{10, 111, (byte) 222, 2};
        byte[] v4Pkt = wrapIpv4Udp(src4, dst4, 54321, 53, dnsQ);

        DnsPacket.ParsedUdpPacket parsed4 = DnsPacket.parseIncomingDns(v4Pkt, v4Pkt.length);
        assertTrue(parsed4 != null, "parsed4 non-null");
        assertTrue(parsed4.ipVersion == 4, "ipVersion == 4");
        assertTrue("googleads.g.doubleclick.net".equals(parsed4.queryDomain), "domain match: " + parsed4.queryDomain);
        assertTrue(parsed4.srcPort == 54321 && parsed4.dstPort == 53, "ports match");

        byte[] nx = DnsPacket.buildNxDomainResponse(parsed4.dnsPayload);
        assertTrue((nx[0] & 0xFF) == 0xAB && (nx[1] & 0xFF) == 0xCD, "txId preserved");
        assertTrue((nx[2] & 0xFF) == 0x81, "QR=1 RD=1");
        assertTrue((nx[3] & 0xFF) == 0x83, "RA=1 RCODE=3 (NXDOMAIN)");

        byte[] resp4 = DnsPacket.buildUdpResponsePacket(parsed4, nx, nx.length);
        assertTrue(DnsPacket.computeChecksum(resp4, 0, 20) == 0, "IPv4 header checksum verifies to 0");
        assertTrue(Arrays.equals(Arrays.copyOfRange(resp4, 12, 16), dst4), "resp srcIp == req dstIp");
        assertTrue(Arrays.equals(Arrays.copyOfRange(resp4, 16, 20), src4), "resp dstIp == req srcIp");
        int rSrcPort = ((resp4[20] & 0xFF) << 8) | (resp4[21] & 0xFF);
        int rDstPort = ((resp4[22] & 0xFF) << 8) | (resp4[23] & 0xFF);
        assertTrue(rSrcPort == 53 && rDstPort == 54321, "resp ports swapped");

        // 2. IPv6 UDP DNS query (HTTPS type 65) + NXDOMAIN + non-zero checksum
        byte[] dnsQ6 = buildDnsQuery(0x1234, "pagead2.googlesyndication.com", 65);
        byte[] src6 = new byte[]{(byte) 0xfd, 0, 0, 1, (byte) 0xfd, 0, 0, 1, (byte) 0xfd, 0, 0, 1, (byte) 0xfd, 0, 0, 1};
        byte[] dst6 = new byte[]{(byte) 0xfd, 0, 0, 1, (byte) 0xfd, 0, 0, 1, (byte) 0xfd, 0, 0, 1, (byte) 0xfd, 0, 0, 2};
        byte[] v6Pkt = wrapIpv6Udp(src6, dst6, 40000, 53, dnsQ6);

        DnsPacket.ParsedUdpPacket parsed6 = DnsPacket.parseIncomingDns(v6Pkt, v6Pkt.length);
        assertTrue(parsed6 != null, "parsed6 non-null");
        assertTrue(parsed6.ipVersion == 6, "ipVersion == 6");
        assertTrue("pagead2.googlesyndication.com".equals(parsed6.queryDomain), "v6 domain match");
        assertTrue(parsed6.qType == 65, "qType == 65");

        byte[] nx6 = DnsPacket.buildNxDomainResponse(parsed6.dnsPayload);
        byte[] resp6 = DnsPacket.buildUdpResponsePacket(parsed6, nx6, nx6.length);
        assertTrue(((resp6[46] & 0xFF) << 8 | (resp6[47] & 0xFF)) != 0, "IPv6 UDP checksum non-zero");

        // 3. Reject incoming DNS response packets (QR=1) so we never loop on non-queries
        byte[] responseAsIncoming = wrapIpv4Udp(src4, dst4, 54321, 53, nx);
        assertTrue(DnsPacket.parseIncomingDns(responseAsIncoming, responseAsIncoming.length) == null,
                "QR=1 packet must be ignored");

        // 4. Truncated response builder (TC=1 fallback when upstream > MTU)
        byte[] tc = DnsPacket.buildTruncatedResponse(dnsQ);
        assertTrue((tc[0] & 0xFF) == 0xAB && (tc[1] & 0xFF) == 0xCD, "TC txId preserved");
        assertTrue((tc[2] & 0xFF) == 0x83, "TC flags QR=1 TC=1 RD=1");
        assertTrue((tc[3] & 0xFF) == 0x80, "TC flags RA=1 RCODE=0");

        System.out.println("ALL_DNS_PACKET_TESTS_PASS");
    }
}
