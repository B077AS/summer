package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ProxyHeaderTest {
    private static final byte[] SIG = {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.ISO_8859_1); }

    private static SocketAddress read(byte[] bytes) throws IOException { return ProxyHeader.read(new ByteArrayInputStream(bytes)); }

    private static boolean rejects(byte[] bytes) {
        try { read(bytes); return false; } catch (IOException e) { return true; }
    }

    /** A v2 header: signature, version+command, family+protocol, length, payload. */
    static byte[] v2(int verCmd, int famProto, byte[] payload) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(SIG);
        o.write(verCmd);
        o.write(famProto);
        o.write(payload.length >> 8);
        o.write(payload.length & 0xFF);
        o.writeBytes(payload);
        return o.toByteArray();
    }

    static byte[] ipv4Block(String src, String dst, int sport, int dport) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.writeBytes(InetAddress.getByName(src).getAddress());
        o.writeBytes(InetAddress.getByName(dst).getAddress());
        o.write(sport >> 8); o.write(sport & 0xFF); o.write(dport >> 8); o.write(dport & 0xFF);
        return o.toByteArray();
    }

    // ------------------------------------------------------------------ v1

    @Test void v1Tcp4() throws Exception {
        assertEquals(new InetSocketAddress(InetAddress.getByName("203.0.113.7"), 54321), read(ascii("PROXY TCP4 203.0.113.7 10.0.0.1 54321 443\r\n")));
    }

    @Test void v1Tcp6() throws Exception {
        assertEquals(new InetSocketAddress(InetAddress.getByName("2001:db8::1"), 1234), read(ascii("PROXY TCP6 2001:db8::1 2001:db8::2 1234 443\r\n")));
    }

    @Test void v1Tcp6OfAnIpv4ClientOnADualStackProxy() throws Exception {
        assertEquals(new InetSocketAddress(InetAddress.getByName("203.0.113.7"), 1234),
                read(ascii("PROXY TCP6 ::ffff:203.0.113.7 ::ffff:10.0.0.1 1234 443\r\n")));
        assertTrue(rejects(ascii("PROXY TCP4 ::ffff:203.0.113.7 10.0.0.1 1234 443\r\n")));
    }

    @Test void v1UnknownMeansUseThePeer() throws Exception {
        assertNull(read(ascii("PROXY UNKNOWN\r\n")));
        assertNull(read(ascii("PROXY UNKNOWN ffff::1 ffff::2 1 2\r\n")), "the rest of an UNKNOWN line is ignored by definition");
    }

    @Test void readsExactlyTheHeaderAndNotOneByteMore() throws Exception {
        ByteArrayInputStream in = new ByteArrayInputStream(ascii("PROXY TCP4 1.2.3.4 5.6.7.8 1 2\r\nGET / HTTP/1.1\r\n"));
        ProxyHeader.read(in);
        assertEquals("GET / HTTP/1.1\r\n", new String(in.readAllBytes(), StandardCharsets.ISO_8859_1));
    }

    @Test void v1MalformedHeadersAreRefused() {
        String[] bad = {
                "PROXY TCP4 203.0.113.7 10.0.0.1 54321 443\n",             // bare LF
                "PROXY TCP4 203.0.113.7 10.0.0.1 54321 443",                // no line end at all
                "PROXY TCP4 203.0.113.7 10.0.0.1 54321\r\n",                // missing field
                "PROXY TCP4 203.0.113.7 10.0.0.1 54321 443 extra\r\n",      // extra field
                "PROXY TCP5 203.0.113.7 10.0.0.1 54321 443\r\n",            // unknown protocol
                "proxy TCP4 203.0.113.7 10.0.0.1 54321 443\r\n",            // case matters
                "PROXY  TCP4 203.0.113.7 10.0.0.1 54321 443\r\n",           // double space
                "PROXY TCP4 999.1.1.1 10.0.0.1 54321 443\r\n",              // octet out of range (must not become a DNS lookup)
                "PROXY TCP4 abcdef 10.0.0.1 54321 443\r\n",                 // hex-looking host name (must not become a DNS lookup)
                "PROXY TCP4 example.com 10.0.0.1 54321 443\r\n",            // a host name
                "PROXY TCP4 010.0.0.1 10.0.0.1 54321 443\r\n",              // leading zero: octal to some parsers
                "PROXY TCP4 2001:db8::1 10.0.0.1 54321 443\r\n",            // IPv6 address in a TCP4 line
                "PROXY TCP6 203.0.113.7 10.0.0.1 54321 443\r\n",            // IPv4 address in a TCP6 line
                "PROXY TCP4 203.0.113.7 10.0.0.1 65536 443\r\n",            // port out of range
                "PROXY TCP4 203.0.113.7 10.0.0.1 0443 443\r\n",             // port with leading zero
                "PROXY TCP4 203.0.113.7 10.0.0.1 -1 443\r\n",
                "PROXY TCP4 203.0.113.7 10.0.0.1 54321 443\u0001\r\n",      // control character
                "PROXY",
                "PROXY\r\n",
                "PROX",
                "",
                "GET / HTTP/1.1\r\n",
        };
        for (String s : bad) assertTrue(rejects(ascii(s)), s.replace("\r", "\\r").replace("\n", "\\n"));
    }

    @Test void v1LongerThan107BytesIsRefused() {
        String ok = "PROXY TCP6 ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff 65535 65535\r\n";
        assertEquals(104, ok.length());
        assertDoesNotThrow(() -> read(ascii(ok)));
        assertTrue(rejects(ascii(ok.substring(0, ok.length() - 2) + "      \r\n")), "more than 107 bytes");
        assertTrue(rejects(ascii("PROXY UNKNOWN " + "x".repeat(200) + "\r\n")), "UNKNOWN does not lift the length limit");
    }

    // ------------------------------------------------------------------ v2

    @Test void v2Tcp4() throws Exception {
        assertEquals(new InetSocketAddress(InetAddress.getByName("203.0.113.7"), 54321), read(v2(0x21, 0x11, ipv4Block("203.0.113.7", "10.0.0.1", 54321, 443))));
    }

    @Test void v2Tcp6() throws Exception {
        byte[] block = new byte[36];
        System.arraycopy(InetAddress.getByName("2001:db8::1").getAddress(), 0, block, 0, 16);
        System.arraycopy(InetAddress.getByName("2001:db8::2").getAddress(), 0, block, 16, 16);
        block[32] = (byte) (4242 >> 8); block[33] = (byte) (4242 & 0xFF); block[34] = 0x01; block[35] = (byte) 0xBB;
        assertEquals(new InetSocketAddress(InetAddress.getByName("2001:db8::1"), 4242), read(v2(0x21, 0x21, block)));
    }

    @Test void v2TlvsAreSkippedAndExactlyTheHeaderIsConsumed() throws Exception {
        byte[] block = ipv4Block("203.0.113.7", "10.0.0.1", 1, 2);
        byte[] withTlv = new byte[block.length + 7];
        System.arraycopy(block, 0, withTlv, 0, block.length);
        withTlv[block.length] = 0x20; withTlv[block.length + 2] = 4;          // some TLV: type 0x20, length 4
        byte[] stream = new byte[16 + withTlv.length + 5];
        byte[] header = v2(0x21, 0x11, withTlv);
        System.arraycopy(header, 0, stream, 0, header.length);
        System.arraycopy(ascii("GET /"), 0, stream, header.length, 5);
        ByteArrayInputStream in = new ByteArrayInputStream(stream);
        assertEquals(new InetSocketAddress(InetAddress.getByName("203.0.113.7"), 1), ProxyHeader.read(in));
        assertEquals("GET /", new String(in.readAllBytes(), StandardCharsets.ISO_8859_1));
    }

    @Test void v2LocalAndUnsupportedFamiliesUseThePeer() throws Exception {
        assertNull(read(v2(0x20, 0x00, new byte[0])), "LOCAL: the proxy's own health check");
        assertNull(read(v2(0x21, 0x00, new byte[0])), "UNSPEC");
        assertNull(read(v2(0x21, 0x12, ipv4Block("1.2.3.4", "5.6.7.8", 1, 2))), "UDP is not HTTP");
        assertNull(read(v2(0x21, 0x31, new byte[216])), "AF_UNIX");
    }

    @Test void v2MalformedHeadersAreRefused() throws Exception {
        byte[] good = v2(0x21, 0x11, ipv4Block("1.2.3.4", "5.6.7.8", 1, 2));
        byte[] badSig = good.clone(); badSig[3] ^= 1;
        assertTrue(rejects(badSig), "signature");
        assertTrue(rejects(v2(0x11, 0x11, ipv4Block("1.2.3.4", "5.6.7.8", 1, 2))), "version 1 in a v2 frame");
        assertTrue(rejects(v2(0x31, 0x11, ipv4Block("1.2.3.4", "5.6.7.8", 1, 2))), "version 3");
        assertTrue(rejects(v2(0x22, 0x11, ipv4Block("1.2.3.4", "5.6.7.8", 1, 2))), "unknown command");
        assertTrue(rejects(v2(0x21, 0x11, new byte[8])), "IPv4 block too short");
        assertTrue(rejects(v2(0x21, 0x21, new byte[20])), "IPv6 block too short");
        byte[] tooBig = new byte[16];
        System.arraycopy(v2(0x21, 0x11, new byte[0]), 0, tooBig, 0, 16);
        tooBig[14] = 0x04; tooBig[15] = 0x00;                                   // claims 1024 bytes of payload
        assertTrue(rejects(tooBig), "payload over the cap is refused before it is read");
        byte[] truncated = new byte[good.length - 3];
        System.arraycopy(good, 0, truncated, 0, truncated.length);
        assertTrue(rejects(truncated), "cut short");
        assertTrue(rejects(new byte[]{0x0D, 0x0A, 0x0D}), "cut inside the signature");
    }

    // ------------------------------------------------------------------ literals and ranges never reach DNS

    @Test void ipLiteralsAreParsedStrictlyAndNeverResolved() {
        assertNotNull(IpLiteral.parse("10.0.0.1"));
        assertNotNull(IpLiteral.parse("::1"));
        assertNotNull(IpLiteral.parse("2001:db8::ff00:42:8329"));
        for (String bad : new String[]{"", "abcdef", "localhost", "example.com", "999.1.1.1", "1.2.3", "1.2.3.4.5", "01.2.3.4", "1.2.3.-4", "1..3.4", ":::", "12345::", "g::1", "1.2.3.4:80", " 1.2.3.4"}) {
            long t0 = System.nanoTime();
            assertNull(IpLiteral.parse(bad), bad);
            assertTrue(System.nanoTime() - t0 < 200_000_000L, "'" + bad + "' took long enough to suggest a DNS lookup");
        }
    }

    @Test void cidrRanges() throws Exception {
        CidrSet set = CidrSet.of("10.0.0.0/8", "192.168.1.5", "fd00::/8", "::1");
        assertTrue(set.contains(new InetSocketAddress(InetAddress.getByName("10.200.3.4"), 1)));
        assertTrue(set.contains(new InetSocketAddress(InetAddress.getByName("192.168.1.5"), 1)));
        assertFalse(set.contains(new InetSocketAddress(InetAddress.getByName("192.168.1.6"), 1)));
        assertFalse(set.contains(new InetSocketAddress(InetAddress.getByName("11.0.0.1"), 1)));
        assertTrue(set.contains(new InetSocketAddress(InetAddress.getByName("fd12:3456::1"), 1)));
        assertTrue(set.contains(new InetSocketAddress(InetAddress.getByName("::1"), 1)));
        assertFalse(set.contains(new InetSocketAddress(InetAddress.getByName("fe80::1"), 1)));
        assertTrue(CidrSet.of("172.16.0.0/12").contains(new InetSocketAddress(InetAddress.getByName("172.31.255.255"), 1)));
        assertFalse(CidrSet.of("172.16.0.0/12").contains(new InetSocketAddress(InetAddress.getByName("172.32.0.0"), 1)));
        assertFalse(CidrSet.of("0.0.0.0/0").contains(null));
        assertTrue(CidrSet.of("0.0.0.0/0").contains(new InetSocketAddress(InetAddress.getByName("8.8.8.8"), 1)));
        for (String bad : new String[]{"localhost", "example.com", "10.0.0.0/33", "10.0.0.0/x", "::1/129", "", "10.0.0.0/-1"}) {
            assertThrows(IllegalArgumentException.class, () -> CidrSet.of(bad), bad);
        }
    }
}
