package io.github.b077as.summer.security;

import io.github.b077as.summer.web.CurrentSite;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.Forbidden;
import io.github.b077as.summer.web.Unauthorized;

import java.net.InetAddress;
import java.util.HexFormat;
import java.util.List;

/** What several ways of logging in read from a request. */
final class Web {
    private Web() { }

    static CidrSet proxies(List<String> trusted) { return CidrSet.of(trusted.toArray(String[]::new)); }

    static String address(Request request, CidrSet proxies) { return Client.of(request, proxies).address(); }

    /** The rest of {@code Authorization: <scheme> ...}, or null when there is none of that scheme. Two headers are refused. */
    static String authorization(Request request, String scheme) {
        List<String> all = request.headers().all("Authorization");
        if (all.isEmpty()) return null;
        if (all.size() > 1) throw new Unauthorized("more than one Authorization header");
        String value = all.getFirst();
        int length = scheme.length();
        return value.length() > length && value.charAt(length) == ' ' && value.regionMatches(true, 0, scheme, 0, length)
                ? value.substring(length + 1).strip() : null;
    }

    /**
     * For a request whose credential a browser attaches by itself (a cookie, HTTP Basic, a client certificate): one that
     * changes something must not come from another web site.
     */
    static void refuseOtherSites(Request request, List<String> trustedOrigins) {
        Method method = request.method();
        if (method == Method.GET || method == Method.HEAD || method == Method.OPTIONS) return;
        String origin = request.headers().first("Origin");
        if (origin != null && (trustedOrigins.contains(origin) || CurrentSite.sharesCredentials(origin))) return;
        String site = request.headers().first("Sec-Fetch-Site");
        boolean other;
        if (site != null) {   // set by the browser, and no page can forge it
            other = !site.equals("same-origin") && !site.equals("none");
        } else if (origin != null) {
            String host = request.headers().first("Host");
            int at = origin.indexOf("://");
            other = host == null || at < 0 || !origin.substring(at + 3).equalsIgnoreCase(host);
        } else {
            other = false;   // not a browser: there is nothing to abuse
        }
        if (other) {
            System.getLogger("io.github.b077as.summer.security.audit").log(System.Logger.Level.INFO, "refused: request from another site");
            throw new Forbidden("request from another site");
        }
    }

    /** An IPv6 client owns a whole /64, so that is what gets counted. */
    static String network(String address) {
        if (address.indexOf(':') < 0) return address;
        try {
            byte[] bytes = InetAddress.ofLiteral(address).getAddress();   // never asks the DNS
            return bytes.length == 16 ? HexFormat.of().formatHex(bytes, 0, 8) + "/64" : address;
        } catch (IllegalArgumentException odd) {
            return address;
        }
    }
}
