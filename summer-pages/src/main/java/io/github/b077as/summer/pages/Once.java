package io.github.b077as.summer.pages;

import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.CurrentSite;
import io.github.b077as.summer.web.SetCookie;
import io.github.b077as.summer.http.CidrSet;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

/**
 * What {@link Redirect#once} hands to the next page, during one request. The browser carries it in a cookie, so any server of
 * several can show it, and nobody needs a session. The page that shows it takes the cookie back.
 */
final class Once {
    static final ScopedValue<Once> CURRENT = ScopedValue.newInstance();

    /** Between the redirect and the page there is only the way back to the browser. */
    private static final Duration KEPT = Duration.ofMinutes(1);
    /** A browser drops a cookie of more than 4096 bytes without a word. */
    private static final int LONGEST = 3500;

    private final Exchange exchange;
    private final CidrSet proxies;
    private Map<String, String> received;
    private String toSend;
    private boolean shown;

    Once(Exchange exchange, CidrSet proxies) {
        this.exchange = exchange;
        this.proxies = proxies;
    }

    /** Refuses here, where the application wrote it, what a browser would not bring back. */
    static String encode(Map<String, String> texts) {
        StringJoiner out = new StringJoiner("&");
        texts.forEach((name, text) -> out.add(base64(name) + "=" + base64(text)));
        if (out.length() > LONGEST) throw new IllegalArgumentException("once() takes a short text, about 2500 letters in all: let the page read the rest itself");
        return out.toString();
    }

    private static String base64(String text) { return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8)); }

    /** What came with the request. It may say anything, so what cannot be read is not there. */
    private static Map<String, String> decode(String cookie) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : cookie.split("&")) {
            int middle = pair.indexOf('=');
            if (middle < 0) continue;
            try {
                out.put(text(pair.substring(0, middle)), text(pair.substring(middle + 1)));
            } catch (IllegalArgumentException notOurs) {
                // somebody else's cookie
            }
        }
        return out;
    }

    private static String text(String base64) { return new String(Base64.getUrlDecoder().decode(base64), StandardCharsets.UTF_8); }

    void send(String encoded) { toSend = encoded; }

    /** @param seen whether what is being written now reaches the browser, and not only a part of the page that it did not ask for */
    String read(String name, boolean seen) {
        if (received == null) {
            String cookie = cookie();
            received = cookie == null ? Map.of() : decode(cookie);
        }
        String text = received.get(name);
        shown |= seen && text != null;
        return text;
    }

    private String cookie() {
        String wanted = name(secure());
        for (String header : exchange.request().headers().all("Cookie")) {
            for (String pair : header.split(";")) {
                String[] parts = pair.strip().split("=", 2);
                if (parts.length == 2 && parts[0].equals(wanted)) return parts[1];
            }
        }
        return null;
    }

    private boolean secure() { return Client.of(exchange.request(), proxies).secure(); }

    /** With the prefix a browser takes the cookie from this host alone. Without HTTPS, as on the own machine, it would not take it at all. */
    private static String name(boolean secure) {
        String site = CurrentSite.current();
        return (secure ? "__Host-once" : "once") + (site.isEmpty() ? "" : "-" + site);
    }

    /** After the answer is written. */
    void finish() {
        if (toSend == null && !shown) return;
        boolean secure = secure();
        SetCookie cookie = toSend == null ? SetCookie.expired(name(secure)) : SetCookie.of(name(secure), toSend).maxAge(KEPT);
        if (!secure) cookie.insecure();
        cookie.addTo(exchange.response());
        // a kept copy of the page would show it again, and to others
        if (toSend == null) exchange.response().setHeader("Cache-Control", "no-store");
    }
}
