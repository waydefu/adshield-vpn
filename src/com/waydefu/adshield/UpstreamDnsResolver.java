package com.waydefu.adshield;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure Android-platform upstream DNS resolver supporting:
 * - Plain UDP (connected socket + strict source & DNS response verification) + RFC 1035 TCP fallback
 * - DNS-over-TLS (DoT, RFC 7858) with reusable TLS socket, protected socket, direct IP bootstrap & strict HTTPS verification
 * - DNS-over-HTTPS (DoH, RFC 8484 POST application/dns-message) over protected TLS socket with direct IP bootstrap,
 *   explicit SNI, strict HTTPS cert/hostname verification, HTTP 200 + Content-Type + size + DNS response validation
 *
 * Security policy:
 * - Every SocketProtector protectUdp/protectTcp return value is checked; protect failure fails closed immediately.
 * - Every transport validates DNS response TXID, QR, Opcode, Question, and RR structure before returning.
 * - Encrypted modes NEVER silently fall back to plaintext DNS on TLS/network/validation failure.
 */
public final class UpstreamDnsResolver {

    public enum Mode {
        PLAIN("標準 DNS (1.1.1.1 / 8.8.8.8)"),
        DOT_CLOUDFLARE("加密 DoT · Cloudflare (1.1.1.1:853)"),
        DOT_GOOGLE("加密 DoT · Google (8.8.8.8:853)"),
        DOH_CLOUDFLARE("加密 DoH · Cloudflare (1.1.1.1)"),
        DOH_GOOGLE("加密 DoH · Google (8.8.8.8)"),
        CUSTOM_DOT("自訂 DoT (IP:Port#Hostname)");

        public final String displayLabel;

        Mode(String displayLabel) {
            this.displayLabel = displayLabel;
        }

        public boolean isEncrypted() {
            return this != PLAIN;
        }

        public static Mode fromName(String name) {
            if (name == null) return PLAIN;
            for (Mode m : values()) {
                if (m.name().equals(name)) return m;
            }
            return PLAIN;
        }
    }

    public interface SocketProtector {
        boolean protectUdp(DatagramSocket socket);
        boolean protectTcp(Socket socket);
    }

    public static final class CustomDotTarget {
        public final String ip;
        public final int port;
        public final String tlsHostname;

        public CustomDotTarget(String ip, int port, String tlsHostname) {
            this.ip = ip;
            this.port = port;
            this.tlsHostname = tlsHostname;
        }
    }

    private static final String[] PLAIN_SERVERS = new String[]{"1.1.1.1", "8.8.8.8"};
    private static final int TIMEOUT_MS = 2200;
    private static final int MAX_DNS_RESP_BYTES = 16 * 1024;
    private static final int MAX_UDP_RECV_ATTEMPTS = 4;
    private static final int MAX_HTTP_HEADER_BYTES = 8 * 1024;

    private final SocketProtector protector;
    private final SSLSocketFactory tlsSocketFactoryOverride;
    private final Object dotIoLock = new Object();
    private final Object dotStateLock = new Object();
    private volatile long dotGeneration;
    // The raw socket is registered before connect and remains available throughout TLS I/O.
    private Socket dotTransport;
    // Only the serialized query changes these fields.
    private SSLSocket reusableDotSocket;
    private String reusableDotKey;
    private long reusableDotGeneration;

    public UpstreamDnsResolver(SocketProtector protector) {
        this(protector, null);
    }

    /**
     * Allows JVM tests to inject a custom SSLSocketFactory trusting an ephemeral loopback test cert.
     * Production callers MUST use {@link #UpstreamDnsResolver(SocketProtector)} (platform default truststore).
     */
    public UpstreamDnsResolver(SocketProtector protector, SSLSocketFactory tlsSocketFactoryOverride) {
        this.protector = protector;
        this.tlsSocketFactoryOverride = tlsSocketFactoryOverride;
    }

    /**
     * Parses custom DoT specification: "ip:port#hostname" or "ip#hostname" (default port 853).
     * Requires an IP literal for bootstrap to avoid recursive DNS loops when VPN is active.
     */
    public static CustomDotTarget parseCustomDotSpec(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int hash = s.indexOf('#');
        if (hash <= 0 || hash >= s.length() - 1) return null;
        String hostPort = s.substring(0, hash).trim();
        String tlsHost = s.substring(hash + 1).trim();
        if (!BlocklistEngine.isValidDomain(tlsHost.toLowerCase(java.util.Locale.US))) return null;

        String ip = hostPort;
        int port = 853;
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0 && hostPort.indexOf(':') == colon) {
            ip = hostPort.substring(0, colon).trim();
            try {
                port = Integer.parseInt(hostPort.substring(colon + 1).trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (port < 1 || port > 65535 || !isIpv4Literal(ip)) return null;
        return new CustomDotTarget(ip, port, tlsHost);
    }

    private static boolean isIpv4Literal(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            try {
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    /**
     * Resolves a raw DNS query using the configured mode.
     * Encrypted modes strictly fail closed (return null) and NEVER fall back to plaintext DNS.
     */
    public byte[] resolve(Mode mode, String customDotSpec, byte[] dnsQuery) {
        return resolve(mode, customDotSpec, dnsQuery, dotGeneration);
    }

    long getDotGeneration() {
        return dotGeneration;
    }

    byte[] resolve(Mode mode, String customDotSpec, byte[] dnsQuery, long generation) {
        if (!isCurrent(generation)) return null;
        if (dnsQuery == null || dnsQuery.length < 12) return null;
        Mode effective = (mode != null) ? mode : Mode.PLAIN;
        switch (effective) {
            case DOT_CLOUDFLARE:
                return queryDot("1.1.1.1", 853, "cloudflare-dns.com", dnsQuery, generation);
            case DOT_GOOGLE:
                return queryDot("8.8.8.8", 853, "dns.google", dnsQuery, generation);
            case DOH_CLOUDFLARE:
                return queryDoh("1.1.1.1", 443, "/dns-query", "cloudflare-dns.com", dnsQuery);
            case DOH_GOOGLE:
                return queryDoh("8.8.8.8", 443, "/dns-query", "dns.google", dnsQuery);
            case CUSTOM_DOT:
                CustomDotTarget target = parseCustomDotSpec(customDotSpec);
                if (target == null) return null;
                return queryDot(target.ip, target.port, target.tlsHostname, dnsQuery, generation);
            case PLAIN:
            default:
                return queryPlainWithTcpFallback(dnsQuery);
        }
    }

    public void closeConnections() {
        cancelDot(false);
    }

    void shutdown() {
        cancelDot(true);
    }

    private boolean isCurrent(long generation) {
        return generation >= 0 && generation == dotGeneration;
    }

    private void cancelDot(boolean shutdown) {
        Socket raw;
        synchronized (dotStateLock) {
            if (dotGeneration < 0) return;
            dotGeneration = shutdown ? -1 : dotGeneration + 1;
            raw = dotTransport;
            dotTransport = null;
        }
        // Close the TCP transport directly. TLS close can wait for the active TLS operation.
        closeSocket(raw);
    }

    private boolean closeDotTransport(long generation) {
        Socket raw;
        synchronized (dotStateLock) {
            if (!isCurrent(generation)) return false;
            raw = dotTransport;
            dotTransport = null;
        }
        closeSocket(raw);
        return true;
    }

    private static void closeSocket(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** Queries DoT with one serialized exchange at a time and at most one reconnect. */
    public byte[] queryDot(String ip, int port, String tlsHostname, byte[] dnsQuery) {
        return queryDot(ip, port, tlsHostname, dnsQuery, dotGeneration);
    }

    private byte[] queryDot(String ip, int port, String tlsHostname, byte[] dnsQuery, long generation) {
        if (dnsQuery == null || dnsQuery.length < 12 || dnsQuery.length > MAX_DNS_RESP_BYTES) return null;
        String key = ip + ":" + port + "#" + tlsHostname;
        synchronized (dotIoLock) {
            for (int attempt = 0; attempt < 2 && isCurrent(generation); attempt++) {
                try {
                    if (reusableDotSocket == null || !key.equals(reusableDotKey) || reusableDotSocket.isClosed()
                            || reusableDotGeneration != generation) {
                        reusableDotSocket = null;
                        if (!closeDotTransport(generation)) return null;
                        Socket raw = new Socket();
                        synchronized (dotStateLock) {
                            if (!isCurrent(generation)) {
                                closeSocket(raw);
                                return null;
                            }
                            dotTransport = raw;
                        }
                        reusableDotSocket = openVerifiedTlsSocket(raw, ip, port, tlsHostname);
                        reusableDotKey = key;
                        reusableDotGeneration = generation;
                    }
                    DataOutputStream out = new DataOutputStream(reusableDotSocket.getOutputStream());
                    out.writeShort(dnsQuery.length);
                    out.write(dnsQuery);
                    out.flush();

                    DataInputStream in = new DataInputStream(reusableDotSocket.getInputStream());
                    int respLen = in.readUnsignedShort();
                    if (respLen >= 12 && respLen <= MAX_DNS_RESP_BYTES) {
                        byte[] resp = new byte[respLen];
                        in.readFully(resp);
                        if (DnsPacket.validateResponseMatchesQuery(dnsQuery, resp)) {
                            return isCurrent(generation) ? resp : null;
                        }
                    }
                    closeDotTransport(generation);
                    reusableDotSocket = null;
                    return null;
                } catch (IOException e) {
                    closeDotTransport(generation);
                    reusableDotSocket = null;
                    if (e instanceof javax.net.ssl.SSLException || "protectTcp failed".equals(e.getMessage())) {
                        return null;
                    }
                }
            }
            return null;
        }
    }

    private SSLSocket openVerifiedTlsSocket(Socket raw, String ip, int port, String tlsHostname) throws IOException {
        boolean ok = false;
        try {
            if (protector != null && !protector.protectTcp(raw)) {
                throw new IOException("protectTcp failed");
            }
            raw.connect(new InetSocketAddress(ip, port), TIMEOUT_MS);
            raw.setSoTimeout(TIMEOUT_MS);

            SSLSocketFactory factory = (tlsSocketFactoryOverride != null)
                    ? tlsSocketFactoryOverride
                    : (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(raw, tlsHostname, port, true);
            SSLParameters params = ssl.getSSLParameters();
            // Strict RFC 2818 / 6125 hostname & certificate verification against tlsHostname
            params.setEndpointIdentificationAlgorithm("HTTPS");
            params.setServerNames(Collections.singletonList(new SNIHostName(tlsHostname)));
            ssl.setSSLParameters(params);
            ssl.setSoTimeout(TIMEOUT_MS);
            ssl.startHandshake();
            ok = true;
            return ssl;
        } finally {
            if (!ok) {
                closeSocket(raw);
            }
        }
    }

    /**
     * Queries DNS-over-HTTPS (RFC 8484 POST application/dns-message) over an explicitly protected TLS socket
     * using direct IP bootstrap + SNI + strict HTTPS hostname/certificate verification.
     * Validates HTTP 200, Content-Type application/dns-message, bounded body size, and DNS response match.
     * Fails closed (returns null) and never falls back to plaintext DNS.
     */
    public byte[] queryDoh(String ip, int port, String path, String expectedHostname, byte[] dnsQuery) {
        if (dnsQuery == null || dnsQuery.length < 12 || dnsQuery.length > MAX_DNS_RESP_BYTES) return null;
        // shortcut: one HTTP/1.1 TLS connection per miss; revisit if paired device measurements breach the budget.
        try (SSLSocket ssl = openVerifiedTlsSocket(new Socket(), ip, port, expectedHostname)) {
            String reqHead = "POST " + path + " HTTP/1.1\r\n"
                    + "Host: " + expectedHostname + "\r\n"
                    + "Content-Type: application/dns-message\r\n"
                    + "Accept: application/dns-message\r\n"
                    + "Content-Length: " + dnsQuery.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream out = ssl.getOutputStream();
            out.write(reqHead.getBytes(StandardCharsets.US_ASCII));
            out.write(dnsQuery);
            out.flush();

            BufferedInputStream in = new BufferedInputStream(ssl.getInputStream());
            String statusLine = readAsciiLine(in, MAX_HTTP_HEADER_BYTES);
            if (statusLine == null) return null;
            String[] statusParts = statusLine.split(" ");
            if (statusParts.length < 2 || !statusParts[0].startsWith("HTTP/1.") || !"200".equals(statusParts[1])) {
                return null;
            }

            boolean contentTypeOk = false;
            boolean chunked = false;
            int contentLength = -1;
            int headerBytes = statusLine.length();
            while (true) {
                String line = readAsciiLine(in, MAX_HTTP_HEADER_BYTES - headerBytes);
                if (line == null) return null;
                headerBytes += line.length() + 2;
                if (headerBytes > MAX_HTTP_HEADER_BYTES) return null;
                if (line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String val = line.substring(colon + 1).trim();
                if ("content-type".equals(name)) {
                    int semi = val.indexOf(';');
                    String mediaType = (semi >= 0 ? val.substring(0, semi) : val).trim().toLowerCase(Locale.US);
                    contentTypeOk = "application/dns-message".equals(mediaType);
                } else if ("content-length".equals(name)) {
                    try {
                        contentLength = Integer.parseInt(val);
                    } catch (NumberFormatException e) {
                        return null;
                    }
                    if (contentLength < 12 || contentLength > MAX_DNS_RESP_BYTES) return null;
                } else if ("transfer-encoding".equals(name)) {
                    if (val.toLowerCase(Locale.US).contains("chunked")) {
                        chunked = true;
                    }
                }
            }
            if (!contentTypeOk || (chunked && contentLength >= 0)) return null;

            byte[] resp = chunked ? readChunkedBody(in) : readFixedOrEofBody(in, contentLength);
            if (resp == null || !DnsPacket.validateResponseMatchesQuery(dnsQuery, resp)) {
                return null;
            }
            return resp;
        } catch (IOException e) {
            return null;
        }
    }

    private static String readAsciiLine(InputStream in, int maxLen) throws IOException {
        if (maxLen <= 0) return null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream(64);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] raw = baos.toByteArray();
                int len = (raw.length > 0 && raw[raw.length - 1] == '\r') ? raw.length - 1 : raw.length;
                return new String(raw, 0, len, StandardCharsets.US_ASCII);
            }
            if (baos.size() >= maxLen) return null;
            baos.write(b);
        }
        return null;
    }

    private static byte[] readFixedOrEofBody(InputStream in, int contentLength) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(contentLength > 0 ? contentLength : 512);
        byte[] buf = new byte[2048];
        int total = 0;
        if (contentLength >= 0) {
            while (total < contentLength) {
                int n = in.read(buf, 0, Math.min(buf.length, contentLength - total));
                if (n < 0) return null; // truncated body
                baos.write(buf, 0, n);
                total += n;
            }
        } else {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_DNS_RESP_BYTES) return null;
                baos.write(buf, 0, n);
            }
        }
        byte[] resp = baos.toByteArray();
        return (resp.length >= 12) ? resp : null;
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        byte[] buf = new byte[2048];
        int total = 0;
        while (true) {
            String sizeLine = readAsciiLine(in, 64);
            if (sizeLine == null) return null;
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkSize;
            try {
                chunkSize = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                return null;
            }
            if (chunkSize < 0) return null;
            if (chunkSize == 0) break;
            if (total + chunkSize > MAX_DNS_RESP_BYTES) return null;
            int rem = chunkSize;
            while (rem > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, rem));
                if (n < 0) return null;
                baos.write(buf, 0, n);
                rem -= n;
                total += n;
            }
            // Consume trailing CRLF after chunk data
            String crlf = readAsciiLine(in, 4);
            if (crlf == null || !crlf.isEmpty()) return null;
        }
        byte[] resp = baos.toByteArray();
        return (resp.length >= 12) ? resp : null;
    }

    private byte[] queryPlainWithTcpFallback(byte[] dnsQuery) {
        for (String server : PLAIN_SERVERS) {
            byte[] udpResp = queryPlainUdp(server, DnsPacket.DNS_PORT, dnsQuery);
            if (udpResp != null) {
                if (DnsPacket.isTruncatedResponse(udpResp)) {
                    byte[] tcpResp = queryPlainTcp(server, DnsPacket.DNS_PORT, dnsQuery);
                    if (tcpResp != null) {
                        return tcpResp;
                    }
                }
                return udpResp;
            }
        }
        return null;
    }

    public byte[] queryPlainUdp(String server, int port, byte[] dnsQuery) {
        if (dnsQuery == null || dnsQuery.length < 12) return null;
        try (DatagramSocket socket = new DatagramSocket()) {
            if (protector != null && !protector.protectUdp(socket)) {
                return null;
            }
            InetAddress addr = InetAddress.getByName(server);
            // Connected UDP socket enforces kernel-level peer IP/port filtering (RFC 5452)
            socket.connect(addr, port);
            socket.send(new DatagramPacket(dnsQuery, dnsQuery.length));

            long deadlineNs = System.nanoTime() + TIMEOUT_MS * 1_000_000L;
            byte[] recvBuf = new byte[4096];
            for (int attempt = 0; attempt < MAX_UDP_RECV_ATTEMPTS; attempt++) {
                long remMs = (deadlineNs - System.nanoTime()) / 1_000_000L;
                if (remMs <= 0L) return null;
                socket.setSoTimeout((int) Math.min(remMs, TIMEOUT_MS));
                DatagramPacket recvPkt = new DatagramPacket(recvBuf, recvBuf.length);
                socket.receive(recvPkt);
                if (!addr.equals(recvPkt.getAddress()) || recvPkt.getPort() != port) {
                    continue;
                }
                int len = recvPkt.getLength();
                if (len < 12 || len > MAX_DNS_RESP_BYTES) {
                    continue;
                }
                byte[] candidate = new byte[len];
                System.arraycopy(recvBuf, 0, candidate, 0, len);
                if (DnsPacket.validateResponseMatchesQuery(dnsQuery, candidate)) {
                    return candidate;
                }
            }
            return null;
        } catch (IOException ignored) {
            return null;
        }
    }

    public byte[] queryPlainTcp(String server, int port, byte[] dnsQuery) {
        if (dnsQuery == null || dnsQuery.length < 12) return null;
        try (Socket socket = new Socket()) {
            if (protector != null && !protector.protectTcp(socket)) {
                return null;
            }
            socket.connect(new InetSocketAddress(server, port), TIMEOUT_MS);
            socket.setSoTimeout(TIMEOUT_MS);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(dnsQuery.length);
            out.write(dnsQuery);
            out.flush();

            DataInputStream in = new DataInputStream(socket.getInputStream());
            int respLen = in.readUnsignedShort();
            if (respLen < 12 || respLen > MAX_DNS_RESP_BYTES) return null;
            byte[] resp = new byte[respLen];
            in.readFully(resp);
            return DnsPacket.validateResponseMatchesQuery(dnsQuery, resp) ? resp : null;
        } catch (IOException ignored) {
            return null;
        }
    }
}
