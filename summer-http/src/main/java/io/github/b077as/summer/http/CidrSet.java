package io.github.b077as.summer.http;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;

/** A set of IP ranges ("10.0.0.0/8", "127.0.0.1", "fd00::/8"). Literals only: parsing never touches DNS. */
final class CidrSet {
    private record Range(byte[] network, int prefixBits) { }

    private final List<Range> ranges = new ArrayList<>();

    static CidrSet of(String... cidrs) {
        CidrSet set = new CidrSet();
        for (String c : cidrs) set.ranges.add(parse(c));
        return set;
    }

    boolean isEmpty() { return ranges.isEmpty(); }

    boolean contains(SocketAddress address) {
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
