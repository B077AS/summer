package io.github.b077as.summer.web;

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
}
