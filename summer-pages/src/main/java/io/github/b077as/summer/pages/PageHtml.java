package io.github.b077as.summer.pages;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * For generated code: where a page is written. Every value goes through a method that escapes it for where it lands. When a
 * request asks for one fragment, the whole template still runs, so that every condition around the fragment applies, and
 * only what is inside the fragment is kept.
 */
public final class PageHtml {
    private final StringBuilder out = new StringBuilder(4096);
    private final Request request;
    private final String target;
    private int inside;
    final ZoneId zone;
    final Locale locale;

    public PageHtml(Request request, Set<String> fragments) {
        this.request = request;
        this.zone = PageFilter.ZONE.isBound() ? PageFilter.ZONE.get() : ZoneId.systemDefault();
        String language = request == null ? null : request.headers().first("Accept-Language");
        Locale asked = language == null ? Locale.ENGLISH : Locale.forLanguageTag(language.split("[,;]", 2)[0].strip());
        this.locale = asked.getLanguage().isEmpty() ? Locale.ENGLISH : asked;
        String wanted = null;
        if (request != null) {
            if (request.headers().first("Summer-Modal") != null) wanted = "modal";
            else if (request.headers().first("HX-Request") != null && request.headers().first("HX-History-Restore-Request") == null) {
                wanted = request.headers().first("HX-Target");
            }
        }
        this.target = wanted != null && fragments.contains(wanted) ? wanted : null;
    }

    private boolean on() { return target == null || inside > 0; }

    public void enter(String fragment) {
        if (inside > 0 || fragment.equals(target)) inside++;
    }

    public void exit() {
        if (inside > 0) inside--;
    }

    /** Template text, as written. */
    public void raw(String text) {
        if (on()) out.append(text);
    }

    public void text(Object value) {
        if (on()) escape(PageRuntime.str(value));
    }

    /** {@code raw(x)} in a template: the value is markup the application vouches for. */
    public void unescaped(Object value) {
        if (on()) out.append(PageRuntime.str(value));
    }

    private void escape(String s) {
        int plain = 0;          // where the run of characters that need nothing began
        for (int i = 0; i < s.length(); i++) {
            String entity = switch (s.charAt(i)) {
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '"' -> "&quot;";
                case '\'' -> "&#39;";
                case 0 -> "\uFFFD";
                default -> null;
            };
            if (entity == null) continue;
            out.append(s, plain, i).append(entity);
            plain = i + 1;
        }
        out.append(s, plain, s.length());
    }

    /** An attribute that is one value: left out when there is none. */
    public void attribute(String name, Object value) {
        Object v = PageRuntime.opt(value);
        if (v == null || !on()) return;
        out.append(' ').append(name).append("=\"");
        escape(PageRuntime.str(v));
        out.append('"');
    }

    /** {@code disabled}, {@code checked} and the like: there or not. */
    public void flag(String name, Object value) {
        if (PageRuntime.truthy(value)) raw(" " + name);
    }

    public void url(String name, Object value) {
        Object v = PageRuntime.opt(value);
        if (v != null) attribute(name, safeUrl(PageRuntime.str(v)));
    }

    /** A value placed inside a URL that the template wrote: it cannot add a segment, a parameter or a scheme. */
    public static String part(Object value) {
        String text = PageRuntime.str(value);
        if (needsNoEncoding(text)) return text;
        String encoded = URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
        return encoded.equals(".") || encoded.equals("..") ? encoded.replace(".", "%252E") : encoded;
    }

    /** An id or a word, as most are. Dots are left to the long way, which watches for {@code ..}. */
    private static boolean needsNoEncoding(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_')) return false;
        }
        return true;
    }

    /** Relative addresses, http, https, mailto and tel; anything else, {@code javascript:} included, goes nowhere. */
    public static String safeUrl(String url) {
        // no scheme to judge: there is no colon, or a path, query or fragment begins before it
        for (int i = 0; ; i++) {
            if (i == url.length()) return url;
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') return url;
            if (c == ':') break;
        }
        StringBuilder bare = new StringBuilder();
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') break;
            if (c > 0x20) bare.append(c);        // browsers skip tabs and line ends inside a scheme
            if (c == ':') {
                String scheme = bare.toString().toLowerCase(Locale.ROOT);
                return Set.of("http:", "https:", "mailto:", "tel:").contains(scheme) ? url : "about:invalid";
            }
        }
        return url;
    }

    /** Text as a JavaScript string that is also safe inside a script element. */
    public void jsText(Object value) {
        Object v = PageRuntime.opt(value);
        if (v == null) raw("null");
        else if (on()) quote(PageRuntime.str(v));
    }

    public void jsKey(Object key) {
        if (!on()) return;
        out.append('[');            // computed, so that a key "__proto__" is only a key
        quote(PageRuntime.str(key));
        out.append(']');
    }

    /** A number or true/false. */
    public void jsValue(Object value) {
        Object v = PageRuntime.opt(value);
        raw(v == null ? "null" : v instanceof java.math.BigDecimal d ? d.toString() : String.valueOf(v));
    }

    private void quote(String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == 0x2028 || c == 0x2029) {
                out.append("\\u");
                for (int shift = 12; shift >= 0; shift -= 4) out.append(Character.forDigit((c >> shift) & 15, 16));
            } else out.append(c);
        }
        out.append('"');
    }

    /** The built-in {@code <sm-pager>}: links that keep the other query parameters. */
    public void pager(Page<?> page, String fragment) {
        if (page == null || page.pages() < 2 || !on()) return;
        List<String> kept = new ArrayList<>();
        String query = request == null ? null : request.rawQuery();
        if (query != null) {
            for (String pair : query.split("&")) {
                if (!pair.isEmpty() && !pair.equals("page") && !pair.startsWith("page=")) kept.add(pair);
            }
        }
        String base = (request == null ? "" : request.rawPath()) + "?" + (kept.isEmpty() ? "" : String.join("&", kept) + "&") + "page=";
        out.append("<nav class=\"pager\">");
        int last = page.pages();
        link(base, page.number() - 1, "&lsaquo;", page.hasPrevious(), false, fragment);
        for (int n = 1; n <= last; n++) {
            if (n == 1 || n == last || Math.abs(n - page.number()) <= 2) {
                link(base, n, String.valueOf(n), true, n == page.number(), fragment);
            } else if (n == 2 || n == last - 1) {
                out.append("<span>&hellip;</span>");
            } else {
                n = n < page.number() ? page.number() - 3 : last - 2;
            }
        }
        link(base, page.number() + 1, "&rsaquo;", page.hasNext(), false, fragment);
        out.append("</nav>");
    }

    private void link(String base, int number, String label, boolean enabled, boolean current, String fragment) {
        if (!enabled) {
            out.append("<span aria-disabled=\"true\">").append(label).append("</span>");
            return;
        }
        String url = base + number;
        // a path starting with // would leave the site
        while (url.startsWith("//")) url = url.substring(1);
        out.append("<a href=\"");
        escape(url);
        out.append('"');
        if (current) out.append(" aria-current=\"page\"");
        if (fragment != null) {
            out.append(" hx-get=\"");
            escape(url);
            out.append("\" hx-target=\"#");
            escape(fragment);
            out.append("\" hx-swap=\"outerHTML\" hx-push-url=\"true\"");
        }
        out.append('>').append(label).append("</a>");
    }

    public void send(Response response) {
        response.header("Vary", "HX-Request, HX-Target, Summer-Modal");
        response.contentType("text/html; charset=utf-8").body(out.toString());
    }

    @Override public String toString() { return out.toString(); }
}
