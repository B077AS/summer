package io.github.b077as.summer.http;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;

/** A set of IP ranges ("10.0.0.0/8", "127.0.0.1", "fd00::/8"). Literals only: parsing never touches DNS. */
public final class CidrSet {
    private record Range(byte[] network, int prefixBits) { }

    private final List<Range> ranges = new ArrayList<>();

    private CidrSet() { }

    /** Throws {@link IllegalArgumentException} for anything that is not an address or a range. */
    public static CidrSet of(String... cidrs) {
        CidrSet set = new CidrSet();
        for (String c : cidrs) set.ranges.add(parse(c));
        return set;
    }

    public boolean isEmpty() { return ranges.isEmpty(); }

    /** True if {@code text} is an IPv4 or IPv6 literal. Never looks anything up. */
    public static boolean isAddress(String text) { return IpLiteral.parse(text) != null; }

    /** False for anything that is not an address literal. */
    public boolean containsAddress(String address) {
        InetAddress parsed = IpLiteral.address(address);
        return parsed != null && contains(new InetSocketAddress(parsed, 0));
    }

    public boolean contains(SocketAddress address) {
        if (!(address instanceof InetSocketAddress isa) || isa.getAddress() == null) return false;
        byte[] ip = isa.getAddress().getAddress();
        for (Range r : ranges) if (r.network().length == ip.length && matches(r, ip)) return true;
        return false;
    }

    private static boolean matches(Range r, byte[] ip) {
        int full = r.prefixBits() / 8, rest = r.prefixBits() % 8;
        for (int i = 0; i < full; i++) if (ip[i] != r.network()[i]) return false;
        if (rest == 0) return true;
        int mask = 0xFF << (8 - rest);
        return (ip[full] & mask) == (r.network()[full] & mask);
    }

    static Range parse(String cidr) {
        String s = cidr.trim();
        int slash = s.indexOf('/');
        String host = slash < 0 ? s : s.substring(0, slash);
        byte[] addr = IpLiteral.parse(host);                                  // literals only: a host name here would mean a DNS lookup
        if (addr == null) throw new IllegalArgumentException("not an IP address or range: " + cidr);
        int bits = addr.length * 8;
        if (slash >= 0) {
            try { bits = Integer.parseInt(s.substring(slash + 1)); } catch (NumberFormatException e) { throw new IllegalArgumentException("bad prefix length: " + cidr); }
            if (bits < 0 || bits > addr.length * 8) throw new IllegalArgumentException("bad prefix length: " + cidr);
        }
        return new Range(addr, bits);
    }
}
