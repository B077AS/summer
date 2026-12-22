package io.github.b077as.summer.web;

import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Request;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Who sent the request, as far as it can be known. {@code X-Forwarded-For}, {@code -Proto} and {@code -Host} count only
 * when the peer is listed in {@code web.forwarded.trusted}; a route takes a {@code Client} parameter to get it.
 *
 * @param address the client's IP address, empty for an in-process request
 * @param scheme  {@code http} or {@code https}
 * @param host    the authority the client asked for, possibly empty
 */
public record Client(String address, String scheme, String host) {
    public boolean secure() { return scheme.equals("https"); }

    /** What the request says, believing {@code X-Forwarded-*} only from a peer in {@code proxies}. */
    public static Client of(Request request, CidrSet proxies) {
        String address = request.remoteAddress() instanceof InetSocketAddress peer && peer.getAddress() != null
                ? peer.getAddress().getHostAddress() : "";
        String scheme = request.isSecure() ? "https" : "http";
        String host = Optional.ofNullable(request.headers().first("Host")).orElse("");
        if (proxies.isEmpty() || !proxies.contains(request.remoteAddress())) return new Client(address, scheme, host);
        List<String> chain = forwarded(request, "X-Forwarded-For");
        for (int i = chain.size() - 1; i >= 0; i--) {   // each proxy appends, so only the right end can be believed
            String hop = chain.get(i);
            if (!CidrSet.isAddress(hop)) break;
            address = hop;
            if (!proxies.containsAddress(hop)) break;
        }
        List<String> protocols = forwarded(request, "X-Forwarded-Proto");
        if (!protocols.isEmpty()) {
            String last = protocols.getLast().toLowerCase(Locale.ROOT);
            if (last.equals("http") || last.equals("https")) scheme = last;
        }
        List<String> hosts = forwarded(request, "X-Forwarded-Host");
        if (!hosts.isEmpty() && hosts.getLast().matches("[A-Za-z0-9.\\-:\\[\\]]{1,255}")) host = hosts.getLast();
        return new Client(address, scheme, host);
    }

    private static List<String> forwarded(Request request, String header) {
        List<String> out = new ArrayList<>();
        for (String line : request.headers().all(header)) {
            for (String item : line.split(",")) if (!item.isBlank()) out.add(item.strip());
        }
        return out;
    }
}
