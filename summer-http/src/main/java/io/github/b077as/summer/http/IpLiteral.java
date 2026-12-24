package io.github.b077as.summer.http;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Parses IP address literals and nothing else. {@code InetAddress.getByName} is NOT safe for this: a string that is not a valid literal
 * (such as "999.1.1.1" or "abcdef") is treated as a host name and sent to DNS, which an attacker-controlled PROXY header must never trigger.
 */
final class IpLiteral {
    private IpLiteral() {}

    /** @return 4 or 16 address bytes, or null if {@code s} is not an IPv4 or IPv6 literal. Never performs a lookup. */
    static byte[] parse(String s) {
        if (s == null || s.isEmpty() || s.length() > 45) return null;
        if (s.indexOf(':') >= 0) return ipv6(s);
        return ipv4(s);
    }

    static InetAddress address(String s) {
        byte[] b = parse(s);
        if (b == null) return null;
        try { return InetAddress.getByAddress(b); } catch (UnknownHostException e) { return null; }
    }

    private static byte[] ipv4(String s) {
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3 || !p.chars().allMatch(c -> c >= '0' && c <= '9')) return null;
            if (p.length() > 1 && p.charAt(0) == '0') return null;          // no leading zeros: "010" is octal to some parsers
            int v = Integer.parseInt(p);
            if (v > 255) return null;
            out[i] = (byte) v;
        }
        return out;
    }

    private static byte[] ipv6(String s) {
        if (!s.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':' || c == '.')) return null;
        if (s.charAt(0) == '.') return null;                    // the JDK takes ".a:b" for a host name and asks DNS
        try {
            // contains ':' so the JDK parses it as an IPv6 literal and never consults DNS; invalid input throws
            byte[] b = InetAddress.getByName(s).getAddress();
            return b.length == 16 ? b : (b.length == 4 && s.contains(".") ? b : null);
        } catch (UnknownHostException | RuntimeException e) {
            return null;
        }
    }
}
