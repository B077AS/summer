package io.github.b077as.summer.web;

import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

/**
 * For pages and generated code: the full address of a path, put together from {@code web.url}. Never from the {@code Host}
 * header, which whoever sends the request chooses: it would end up in links, e-mails and caches.
 */
public final class SiteUrl {
    private static final HexFormat HEX = HexFormat.of().withUpperCase();
    private static final String PLAIN = "-._~!$&'()*+,;=:@";        // RFC 3986: what a path segment holds as it is

    private SiteUrl() { }

    /** {@code https://example.com} of {@code https://example.com/}. A value that is no such address stops the start. */
    public static String base(String property, String text) {
        String url = text.strip();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        try {
            URI uri = new URI(url);
            boolean web = "https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme());
            if (web && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null) return url;
        } catch (URISyntaxException e) {
            // reported below
        }
        throw new IllegalStateException(property + " is the public address of the site, such as https://example.com, not " + text);
    }

    /**
     * The full address of a path of the site, which may have a query and a fragment. Characters that no address holds are
     * percent-encoded.
     */
    public static String of(String base, String path) {
        // without the slash "@evil.example" would make another site of it
        if (!path.startsWith("/")) throw new IllegalArgumentException("a path of this site starts with /, not " + path);
        StringBuilder out = new StringBuilder(base.length() + path.length()).append(base);
        encode(path, PLAIN + "/?#", true, out);
        return out.toString();
    }

    /**
     * The full address of what a request asked for, without its query. Each segment is decoded and encoded again, so that
     * {@code /caf%c3%a9} and {@code /caf%C3%A9} have one address.
     */
    static String page(String base, String rawPath) {
        StringBuilder out = new StringBuilder(base);
        for (String segment : rawPath.substring(1).split("/", -1)) encode(Urls.decode(segment, false), PLAIN, false, out.append('/'));
        return out.toString();
    }

    /** @param escaped whether {@code %2F} in the text is an escape already, or three characters */
    private static void encode(String text, String plain, boolean escaped, StringBuilder out) {
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            boolean escape = escaped && c == '%' && i + 2 < text.length() && HexFormat.isHexDigit(text.charAt(i + 1)) && HexFormat.isHexDigit(text.charAt(i + 2));
            if (escape || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || plain.indexOf(c) >= 0) {
                out.appendCodePoint(c);
            } else {
                for (byte b : Character.toString(c).getBytes(StandardCharsets.UTF_8)) HEX.toHexDigits(out.append('%'), b);
            }
            i += Character.charCount(c);
        }
    }
}
