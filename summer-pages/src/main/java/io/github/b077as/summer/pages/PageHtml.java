package io.github.b077as.summer.pages;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.web.Call;
import io.github.b077as.summer.web.Input;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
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
    private final Call call;                // null outside a request
    private final Request request;
    private final PageViews app;            // null when neither the application nor a request writes the page
    private final String target;
    private int inside;
    final ZoneId zone;
    final Locale locale;

    private final PageBundle messages;

    /** A page for a request: its language and the fragment it asks for. */
    public PageHtml(Call call, Set<String> fragments, PageBundle messages, PageViews app) {
        this(call, fragments, messages, app, locale(call.request(), messages));
    }

    /** A page outside a request, such as an e-mail. */
    public PageHtml(Locale locale, Set<String> fragments, PageBundle messages) {
        this(null, fragments, messages, PageViews.CURRENT.isBound() ? PageViews.CURRENT.get() : null, locale);
    }

    private PageHtml(Call call, Set<String> fragments, PageBundle messages, PageViews app, Locale locale) {
        this.call = call;
        this.request = call == null ? null : call.request();
        this.app = app;
        this.messages = messages;
        this.locale = locale;
        this.zone = app == null ? ZoneId.systemDefault() : app.zone;
        String wanted = null;
        if (request != null) {
            if (request.headers().first("Summer-Modal") != null) wanted = "modal";
            else if (request.headers().first("HX-Request") != null && request.headers().first("HX-History-Restore-Request") == null) {
                wanted = id(request.headers().first("HX-Target"));
            }
        }
        this.target = wanted != null && fragments.contains(wanted) ? wanted : null;
    }

    /** htmx names the target as {@code section#notes}, or only {@code section} when it has no id. */
    private static String id(String target) {
        int at = target == null ? -1 : target.indexOf('#');
        return at < 0 ? null : target.substring(at + 1);
    }

    /** With translations, only the languages there are count; without, dates and numbers follow the browser. */
    private static Locale locale(Request request, PageBundle messages) {
        String header = request.headers().first("Accept-Language");
        if (messages.translated()) return messages.choose(cookie(request), header);
        Locale asked = header == null ? null : PageBundle.locale(header.split("[,;]", 2)[0]);
        return asked == null ? Locale.ENGLISH : asked;
    }

    private static String cookie(Request request) {
        for (String header : request.headers().all("Cookie")) {
            for (String pair : header.split(";")) {
                String[] parts = pair.strip().split("=", 2);
                if (parts.length == 2 && parts[0].equals("lang")) return parts[1];
            }
        }
        return null;
    }

    public String language() { return locale.toLanguageTag(); }

    /** An {@link EveryPage}. */
    public <T> T data(Class<T> type) {
        if (app == null) throw new IllegalStateException(type.getSimpleName() + " is part of the application: let its PageRenderer write the page");
        return app.data(type);
    }

    /** {@code url('/docs')}: the full address, for what is read away from the site. */
    public String url(Object path) {
        String text = PageRuntime.str(path);
        if (call != null) return call.url(text);
        if (app == null) throw new IllegalStateException("url('" + text + "') needs the application's web.url: let its PageRenderer write the page");
        return app.url(text);
    }

    /** {@code once('saved')}: what {@link Redirect#once} sent along, or null. Outside a request there is nothing. */
    public String once(Object name) {
        return call == null || !Once.CURRENT.isBound() ? null : Once.CURRENT.get().read(PageRuntime.str(name), on());
    }

    /** {@code msg('key', a, b)}: {@code {0}} and {@code {1}} in the text are the values. A missing key shows itself. */
    public String message(String key, Object[] values) {
        String text = messages.get(locale, key);
        return text == null ? "??" + key + "??" : fill(text, values);
    }

    /** A message that may not be there. */
    String optional(String key, Object... values) {
        String text = messages.get(locale, key);
        return text == null ? null : fill(text, values);
    }

    private String fill(String text, Object[] values) {
        // one pass, so that a value that looks like a placeholder stays what it is
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '{' && i + 2 < text.length() && text.charAt(i + 2) == '}') {
                int at = text.charAt(i + 1) - '0';
                if (at >= 0 && at < values.length) {
                    Object value = PageRuntime.opt(values[at]);
                    out.append(value instanceof Number n && !PageRuntime.vast(n) ? NumberFormat.getNumberInstance(locale).format(n) : PageRuntime.str(value));
                    i += 2;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    /** {@code error(form, 'field')}: the field's error, translated if there is an {@code error.<code>} message. */
    public String error(Input<?> form, String field) {
        if (form == null) return null;
        String english = form.error(field).orElse(null);
        List<String> code = form.code(field);
        if (english == null || code.isEmpty()) return english;
        String translated = optional("error." + code.getFirst(), code.subList(1, code.size()).toArray());
        return translated == null ? english : translated;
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

    /** The question of {@code hx-confirm}. htmx runs one that starts with {@code js:}: after a space it is only text. */
    public void confirm(String name, Object value) {
        Object v = PageRuntime.opt(value);
        if (v == null) return;
        String text = PageRuntime.str(v);
        attribute(name, text.startsWith("js:") || text.startsWith("javascript:") ? " " + text : text);
    }

    /** The classes of an element that has only conditional ones, each with a space before it. */
    public void classes(String names) {
        if (!names.isEmpty()) raw(" class=\"" + names.substring(1) + "\"");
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

    /** A path that a template began with one slash: two of them, once a value between them is empty, would name another site. */
    public static String local(String path) {
        while (path.startsWith("//")) path = path.substring(1);
        return path;
    }

    /** An address that begins with a value. One that names no other site by itself does not with what follows, as {@code /} and {@code /x} would. */
    public static String from(String base, String rest) {
        return base.startsWith("//") ? base + rest : local(base + rest);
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

    /**
     * The built-in {@code <sm-seo>}: title, description, the address that counts for this page, and what a link to it shows elsewhere.
     * A page that is not to be found, as any error is, names no address.
     */
    public void seo(Object title, Object description, Object image, Object type, Object site, Object path, boolean hidden) {
        if (!on()) return;
        String name = PageRuntime.str(title), about = PageRuntime.str(description), picture = PageRuntime.str(image), at = PageRuntime.str(path);
        boolean noindex = hidden || call != null && call.response().status() >= 400;
        String address = noindex ? "" : !at.isEmpty() ? url(at) : call != null ? call.url() : "";
        if (!picture.isEmpty()) picture = picture.startsWith("/") ? url(picture) : web(picture) ? picture : "";
        out.append("<title>");
        escape(name);
        out.append("</title>\n");
        meta("name", "description", about);
        meta("name", "robots", noindex ? "noindex" : picture.isEmpty() ? "" : "max-image-preview:large");
        if (!address.isEmpty()) {
            out.append("<link rel=\"canonical\" href=\"");
            escape(address);
            out.append("\">\n");
        }
        meta("property", "og:type", type == null ? "website" : PageRuntime.str(type));
        meta("property", "og:site_name", PageRuntime.str(site));
        meta("property", "og:url", address);
        meta("property", "og:title", name);
        meta("property", "og:description", about);
        meta("property", "og:image", picture);
        meta("name", "twitter:card", picture.isEmpty() ? "summary" : "summary_large_image");     // the rest it takes from og:
    }

    private void meta(String kind, String name, String content) {
        if (content.isEmpty()) return;
        out.append("<meta ").append(kind).append("=\"").append(name).append("\" content=\"");
        escape(content);
        out.append("\">\n");
    }

    private static boolean web(String url) { return url.regionMatches(true, 0, "https://", 0, 8) || url.regionMatches(true, 0, "http://", 0, 7); }

    /** Text as a JavaScript string that is also safe inside a script element. */
    public void jsText(Object value) {
        Object v = PageRuntime.opt(value);
        if (v == null) raw("null");
        else if (on()) quote(PageRuntime.str(v));
    }

    public void jsKey(Object key) {
        if (!on()) return;
        out.append('[');            // computed, so that a key "__proto__" is only a key
        quote(key instanceof Enum<?> e ? e.name() : String.valueOf(key));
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
        String url = local(base + number);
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
        response.header("Vary", "HX-Request, HX-Target, Summer-Modal" + (messages.translated() ? ", Accept-Language, Cookie" : ""));
        response.contentType("text/html; charset=utf-8").body(out.toString());
    }

    @Override public String toString() { return out.toString(); }
}
