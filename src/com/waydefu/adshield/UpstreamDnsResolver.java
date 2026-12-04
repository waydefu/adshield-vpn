package com.waydefu.adshield;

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
import java.net.URL;
import java.util.Collections;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure Android-platform upstream DNS resolver supporting:
 * - Plain UDP + RFC 1035 TCP fallback
 * - DNS-over-TLS (DoT, RFC 7858) with reusable TLS socket, direct IP bootstrap & strict hostname/cert verification
 * - DNS-over-HTTPS (DoH, RFC 8484 POST application/dns-message) with direct IP bootstrap & strict TLS verification
 *
 * Security policy: encrypted modes NEVER silently fall back to plaintext DNS on TLS/network failure.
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

    private final SocketProtector protector;
    private final Object dotLock = new Object();
    private SSLSocket reusableDotSocket;
    private String reusableDotKey;

    public UpstreamDnsResolver(SocketProtector protector) {
        this.protector = protector;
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
        if (dnsQuery == null || dnsQuery.length < 12) return null;
        Mode effective = (mode != null) ? mode : Mode.PLAIN;
        switch (effective) {
            case DOT_CLOUDFLARE:
                return queryDot("1.1.1.1", 853, "cloudflare-dns.com", dnsQuery);
            case DOT_GOOGLE:
                return queryDot("8.8.8.8", 853, "dns.google", dnsQuery);
            case DOH_CLOUDFLARE:
                return queryDoh("https://1.1.1.1/dns-query", "cloudflare-dns.com", dnsQuery);
            case DOH_GOOGLE:
                return queryDoh("https://8.8.8.8/dns-query", "dns.google", dnsQuery);
            case CUSTOM_DOT:
                CustomDotTarget target = parseCustomDotSpec(customDotSpec);
                if (target == null) return null;
                return queryDot(target.ip, target.port, target.tlsHostname, dnsQuery);
            case PLAIN:
            default:
                return queryPlainWithTcpFallback(dnsQuery);
        }
    }

    public void closeConnections() {
        synchronized (dotLock) {
            closeReusableDotLocked();
        }
    }

    private void closeReusableDotLocked() {
        if (reusableDotSocket != null) {
            try {
                reusableDotSocket.close();
            } catch (IOException ignored) {
            }
            reusableDotSocket = null;
            reusableDotKey = null;
        }
    }

    /**
     * Queries DNS-over-TLS (RFC 7858) with strict platform certificate + HTTPS hostname verification.
     * Publicly callable for JVM TLS negative tests.
     */
    public byte[] queryDot(String ip, int port, String tlsHostname, byte[] dnsQuery) {
        String key = ip + ":" + port + "#" + tlsHostname;
        synchronized (dotLock) {
            // Try reusable connection first, then reconnect once on stale socket
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    if (reusableDotSocket == null || reusableDotSocket.isClosed() || !key.equals(reusableDotKey)) {
                        closeReusableDotLocked();
                        reusableDotSocket = openVerifiedTlsSocket(ip, port, tlsHostname);
                        reusableDotKey = key;
                    }
                    DataOutputStream out = new DataOutputStream(reusableDotSocket.getOutputStream());
                    out.writeShort(dnsQuery.length);
                    out.write(dnsQuery);
                    out.flush();

                    DataInputStream in = new DataInputStream(reusableDotSocket.getInputStream());
                    int respLen = in.readUnsignedShort();
                    if (respLen < 12 || respLen > MAX_DNS_RESP_BYTES) {
                        closeReusableDotLocked();
                        return null;
                    }
                    byte[] resp = new byte[respLen];
                    in.readFully(resp);
                    return resp;
                } catch (IOException e) {
                    closeReusableDotLocked();
                    // Never retry on TLS handshake / certificate errors (fail closed immediately)
                    if (e instanceof javax.net.ssl.SSLException) {
                        return null;
                    }
                }
            }
            return null;
        }
    }

    private SSLSocket openVerifiedTlsSocket(String ip, int port, String tlsHostname) throws IOException {
        Socket raw = new Socket();
        boolean ok = false;
        try {
            if (protector != null) {
                protector.protectTcp(raw);
            }
            raw.connect(new InetSocketAddress(ip, port), TIMEOUT_MS);
            raw.setSoTimeout(TIMEOUT_MS);

            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket ssl = (SSLSocket) factory.createSocket(raw, tlsHostname, port, true);
            SSLParameters params = ssl.getSSLParameters();
            // Strict RFC 2818 / 6125 hostname & certificate verification against tlsHostname
            params.setEndpointIdentificationAlgorithm("HTTPS");
            try {
                params.setServerNames(Collections.singletonList(new SNIHostName(tlsHostname)));
            } catch (Throwable ignored) {
            }
            ssl.setSSLParameters(params);
            ssl.setSoTimeout(TIMEOUT_MS);
            ssl.startHandshake();
            ok = true;
            return ssl;
        } finally {
            if (!ok) {
                try {
                    raw.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /**
     * Queries DNS-over-HTTPS (RFC 8484 POST application/dns-message) using direct IP bootstrap.
     * Note: AdShield's own package is excluded from VPN routing (or protected), preventing loops.
     */
    private byte[] queryDoh(String endpointUrl, String expectedHostname, byte[] dnsQuery) {
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl);
            conn = (HttpsURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/dns-message");
            conn.setRequestProperty("Accept", "application/dns-message");
            conn.setRequestProperty("Host", expectedHostname);
            conn.setHostnameVerifier((hostname, session) ->
                    HttpsURLConnection.getDefaultHostnameVerifier().verify(expectedHostname, session));

            try (OutputStream os = conn.getOutputStream()) {
                os.write(dnsQuery);
            }
            if (conn.getResponseCode() != HttpsURLConnection.HTTP_OK) {
                return null;
            }
            try (InputStream is = conn.getInputStream()) {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                byte[] buf = new byte[2048];
                int n;
                int total = 0;
                while ((n = is.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_DNS_RESP_BYTES) return null;
                    baos.write(buf, 0, n);
                }
                byte[] resp = baos.toByteArray();
                return (resp.length >= 12) ? resp : null;
            }
        } catch (IOException e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private byte[] queryPlainWithTcpFallback(byte[] dnsQuery) {
        for (String server : PLAIN_SERVERS) {
            byte[] udpResp = queryPlainUdp(server, dnsQuery);
            if (udpResp != null && udpResp.length >= 12) {
                if (DnsPacket.isTruncatedResponse(udpResp)) {
                    byte[] tcpResp = queryPlainTcp(server, dnsQuery);
                    if (tcpResp != null && tcpResp.length >= 12) {
                        return tcpResp;
                    }
                }
                return udpResp;
            }
        }
        return null;
    }

    private byte[] queryPlainUdp(String server, byte[] dnsQuery) {
        try (DatagramSocket socket = new DatagramSocket()) {
            if (protector != null) {
                protector.protectUdp(socket);
            }
            socket.setSoTimeout(TIMEOUT_MS);
            InetAddress addr = InetAddress.getByName(server);
            socket.send(new DatagramPacket(dnsQuery, dnsQuery.length, addr, DnsPacket.DNS_PORT));

            byte[] recvBuf = new byte[4096];
            DatagramPacket recvPkt = new DatagramPacket(recvBuf, recvBuf.length);
            socket.receive(recvPkt);
            byte[] result = new byte[recvPkt.getLength()];
            System.arraycopy(recvBuf, 0, result, 0, recvPkt.getLength());
            return result;
        } catch (IOException ignored) {
            return null;
        }
    }

    private byte[] queryPlainTcp(String server, byte[] dnsQuery) {
        try (Socket socket = new Socket()) {
            if (protector != null) {
                protector.protectTcp(socket);
            }
            socket.connect(new InetSocketAddress(server, DnsPacket.DNS_PORT), TIMEOUT_MS);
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
            return resp;
        } catch (IOException ignored) {
            return null;
        }
    }
}
