package io.github.b077as.summer.http;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The HAProxy PROXY protocol, versions 1 (text) and 2 (binary): the first bytes a load balancer sends so the server learns the real client
 * address. Reads exactly the header and not one byte more (the next byte belongs to HTTP or to the TLS handshake). Strict: anything unexpected is an
 * {@link IOException} and the caller drops the connection. Addresses are parsed from literals, never resolved.
 */
final class ProxyHeader {
    private ProxyHeader() {}

    static final int V1_MAX = 107;
    static final int V2_MAX_PAYLOAD = 536;                       // 216 for addresses, the rest for TLVs we ignore
    private static final byte[] V2_SIGNATURE = {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};

    /** @return the client address the proxy announces, or null when the header carries none (v1 UNKNOWN, v2 LOCAL or an unsupported family): use the TCP peer */
    static SocketAddress read(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) throw new EOFException("connection closed before the PROXY header");
        if (first == 'P') return readV1(in);
        if (first == V2_SIGNATURE[0]) return readV2(in);
        throw new IOException("not a PROXY protocol header");
    }

    // ---------------------------------------------------------------- version 1

    private static SocketAddress readV1(InputStream in) throws IOException {
        byte[] line = new byte[V1_MAX];
        line[0] = 'P';
        int n = 1;
        while (true) {
            int b = in.read();
            if (b < 0) throw new EOFException("PROXY v1 header cut short");
            if (n >= V1_MAX) throw new IOException("PROXY v1 header longer than " + V1_MAX + " bytes");
            line[n++] = (byte) b;
            if (b == '\n') break;
        }
        if (n < 2 || line[n - 2] != '\r') throw new IOException("PROXY v1 header must end with CRLF");
        for (int i = 0; i < n - 2; i++) if (line[i] < 0x20 || line[i] > 0x7E) throw new IOException("control character in PROXY v1 header");
        String[] f = new String(line, 0, n - 2, StandardCharsets.US_ASCII).split(" ", -1);
        if (!f[0].equals("PROXY")) throw new IOException("not a PROXY protocol header");
        if (f.length >= 2 && f[1].equals("UNKNOWN")) return null;          // the rest of the line is ignored by definition
        if (f.length != 6 || !(f[1].equals("TCP4") || f[1].equals("TCP6"))) throw new IOException("malformed PROXY v1 header");
        boolean v4 = f[1].equals("TCP4");
        InetAddress src = literal(f[2], v4);
        literal(f[3], v4);                                                   // destination is validated but not needed
        return new InetSocketAddress(src, port(f[4]));
    }

    private static InetAddress literal(String s, boolean v4) throws IOException {
        byte[] b = IpLiteral.parse(s);                                      // literals only: never a DNS lookup
        if (b == null) throw new IOException("bad address in PROXY v1 header: " + s);
        // by how it is written: ::ffff:1.2.3.4, an IPv4 client on a proxy's IPv6 socket, is 4 bytes to the JDK
        if (v4 == s.indexOf(':') >= 0) throw new IOException("address family mismatch in PROXY v1 header");
        return IpLiteral.address(s);
    }

    private static int port(String s) throws IOException {
        if (!s.matches("\\d{1,5}")) throw new IOException("bad port in PROXY v1 header: " + s);
        int p = Integer.parseInt(s);
        if (p > 65535 || (s.length() > 1 && s.charAt(0) == '0')) throw new IOException("bad port in PROXY v1 header: " + s);
        return p;
    }

    // ---------------------------------------------------------------- version 2

    private static SocketAddress readV2(InputStream in) throws IOException {
        byte[] head = new byte[16];
        head[0] = V2_SIGNATURE[0];
        readFully(in, head, 1, 15);
        if (!Arrays.equals(Arrays.copyOf(head, 12), V2_SIGNATURE)) throw new IOException("bad PROXY v2 signature");
        int verCmd = head[12] & 0xFF;
        if ((verCmd >> 4) != 2) throw new IOException("unsupported PROXY protocol version " + (verCmd >> 4));
        int cmd = verCmd & 0x0F;
        if (cmd > 1) throw new IOException("unknown PROXY v2 command " + cmd);
        int famProto = head[13] & 0xFF;
        int len = ((head[14] & 0xFF) << 8) | (head[15] & 0xFF);
        if (len > V2_MAX_PAYLOAD) throw new IOException("PROXY v2 payload of " + len + " bytes is too large");
        byte[] payload = new byte[len];
        readFully(in, payload, 0, len);
        if (cmd == 0) return null;                                          // LOCAL: the proxy's own health check, no client address
        int family = famProto >> 4, transport = famProto & 0x0F;
        if (transport != 1) return null;                                    // only TCP (STREAM) carries HTTP; UDP and unspec: use the peer
        if (family == 1) {
            if (len < 12) throw new IOException("PROXY v2 IPv4 block too short");
            return new InetSocketAddress(InetAddress.getByAddress(Arrays.copyOfRange(payload, 0, 4)), ((payload[8] & 0xFF) << 8) | (payload[9] & 0xFF));
        }
        if (family == 2) {
            if (len < 36) throw new IOException("PROXY v2 IPv6 block too short");
            return new InetSocketAddress(InetAddress.getByAddress(Arrays.copyOfRange(payload, 0, 16)), ((payload[32] & 0xFF) << 8) | (payload[33] & 0xFF));
        }
        return null;                                                        // AF_UNSPEC / AF_UNIX
    }

    private static void readFully(InputStream in, byte[] b, int off, int len) throws IOException {
        int done = 0;
        while (done < len) {
            int n = in.read(b, off + done, len - done);
            if (n < 0) throw new EOFException("PROXY header cut short");
            done += n;
        }
    }
}
