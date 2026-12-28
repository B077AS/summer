package io.github.b077as.summer.web;

import io.github.b077as.json.TypeRef;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** One matched request: what generated route code and resolvers read from, and write the result to. */
public final class Call {
    private final Exchange exchange;
    private final Map<String, String> path;
    private final Router router;
    private Map<String, List<String>> query;
    private Form form;
    private Spool spool;

    Call(Exchange exchange, Map<String, String> path, Router router) {
        this.exchange = exchange;
        this.path = path;
        this.router = router;
    }

    public Request request() { return exchange.request(); }

    public Response response() { return exchange.response(); }

    /**
     * For a {@link Catch} method that returns a page: sets the status and headers of {@code thrown}. A client that did not
     * ask for a page gets the answer it would get without the method, so {@code thrown} is thrown again.
     */
    public void errorPage(Exception thrown) throws Exception {
        response().header("Vary", "Accept, HX-Request");
        String accept = request().headers().first("Accept");
        double page = accept == null ? -1 : Accept.quality(accept, "text/html");
        boolean wanted = page > 0 && page >= Accept.quality(accept, "application/json");
        if (!wanted && !"true".equals(request().headers().first("HX-Request"))) throw thrown;
        if (thrown instanceof HttpError e) {
            response().status(e.status());
            e.headers().forEach(response()::setHeader);
        }
    }

    private static <T> T convert(String what, String text, Function<String, T> type) {
        try {
            return type.apply(text);
        } catch (RuntimeException e) {
            throw new BadRequest("invalid value for " + what);
        }
    }

    public <T> T path(String name, Function<String, T> type) { return convert(name, path.get(name), type); }

    private List<String> values(String name) {
        if (query == null) query = Urls.query(request().rawQuery());
        return query.getOrDefault(name, List.of());
    }

    public <T> T query(String name, Function<String, T> type) {
        return optionalQuery(name, type).orElseThrow(() -> new BadRequest("missing query parameter " + name));
    }

    public <T> Optional<T> optionalQuery(String name, Function<String, T> type) {
        List<String> found = values(name);
        return found.isEmpty() ? Optional.empty() : Optional.of(convert(name, found.getFirst(), type));
    }

    public <T> List<T> queryList(String name, Function<String, T> type) {
        List<T> out = new ArrayList<>();
        for (String v : values(name)) out.add(convert(name, v, type));
        return out;
    }

    public String header(String name) {
        return optionalHeader(name).orElseThrow(() -> new BadRequest("missing header " + name));
    }

    public Optional<String> optionalHeader(String name) { return Optional.ofNullable(request().headers().first(name)); }

    public String cookie(String name) {
        return optionalCookie(name).orElseThrow(() -> new BadRequest("missing cookie " + name));
    }

    /** The first cookie of that name. */
    public Optional<String> optionalCookie(String name) {
        for (String header : request().headers().all("Cookie")) {
            for (String pair : header.split(";")) {
                int eq = pair.indexOf('=');
                if (eq < 0 || !pair.substring(0, eq).strip().equals(name)) continue;
                String value = pair.substring(eq + 1).strip();
                boolean quoted = value.length() > 1 && value.startsWith("\"") && value.endsWith("\"");
                return Optional.of(quoted ? value.substring(1, value.length() - 1) : value);
            }
        }
        return Optional.empty();
    }

    /** See {@link Client}. */
    public Client client() { return Client.of(request(), router.options.trustedProxies()); }

    private String mediaType() {
        String contentType = request().headers().first("Content-Type");
        return contentType == null ? "" : contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
    }

    /**
     * A browser sends forms and plain text to any site without asking, cookies included. So for those types the request
     * must come from the application's own origin or one listed in {@code web.cors.origins}.
     */
    private void refuseOtherSites() {
        String origin = request().headers().first("Origin");
        if (origin != null && router.options.origins().contains(origin)) return;
        // set by the browser and no page can forge it: a proxy may have changed Host, and then Origin does not match it
        String site = request().headers().first("Sec-Fetch-Site");
        if ("same-origin".equals(site) || "none".equals(site)) return;
        boolean crossSite = "cross-site".equalsIgnoreCase(site);
        if (origin != null) {
            int scheme = origin.indexOf("://");
            crossSite |= scheme < 0 || !origin.substring(scheme + 3).equalsIgnoreCase(client().host());
        }
        if (crossSite) throw new Forbidden("cross-site form submission");
    }

    /** The form body. */
    public Form form() {
        if (form != null) return form;
        String media = mediaType();
        if (media.equals("multipart/form-data")) {
            refuseOtherSites();
            String type = request().headers().first("Content-Type");
            if (!request().isStreamed()) return form = Multipart.parse(type, request().body(), router.options.maxFormParts());
            spool = new Spool(router.options.uploads());
            try {
                return form = Multipart.parse(type, request().bodyStream(), router.options.maxFormParts(), spool);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        if (media.equals("application/x-www-form-urlencoded")) {
            refuseOtherSites();
            return form = new Form(Urls.form(text(), router.options.maxFormParts()), Map.of());
        }
        throw new HttpError(Status.UNSUPPORTED_MEDIA_TYPE, "send a form");
    }

    /** The body of a form without files. As in the other kind of form, text has a limit of its own where a route takes large files. */
    private byte[] text() {
        if (!request().isStreamed()) return request().body();
        try {
            byte[] text = request().bodyStream().readNBytes(Multipart.MAX_TEXT + 1);
            if (text.length > Multipart.MAX_TEXT) throw new HttpError(Status.CONTENT_TOO_LARGE, "the text fields of the form are too large");
            return text;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The body as it arrives, whatever it is. */
    public InputStream stream() {
        refuseOtherSites();          // no content type is asked for here, so it may be one that needs no permission
        return request().bodyStream();
    }

    /** The route has returned: what it did not keep goes. */
    void end() { if (spool != null) spool.delete(); }

    /**
     * For generated code: a form read into a record, with what is wrong with it kept beside each field, so that the page can
     * say so. {@code binder} returns null when a field could not be read.
     */
    public <T> Input<T> input(Function<Binding, T> binder) {
        Binding binding = new Binding(form());
        T value = binder.apply(binding);
        return new Input<>(binding, value);
    }

    public Upload upload(String name) {
        return form().file(name).orElseThrow(() -> new BadRequest("missing file " + name));
    }

    /**
     * The body, as JSON or in the format of a {@link BodyCodec}. The content type is required: a form on another site
     * cannot send {@code application/json} without the browser asking permission first.
     */
    public Object body(Type type) {
        String media = mediaType();
        for (BodyCodec codec : router.codecs) {
            if (!codec.mediaType().equalsIgnoreCase(media)) continue;
            if (media.equals("text/plain") || media.equals("application/x-www-form-urlencoded") || media.equals("multipart/form-data")) refuseOtherSites();
            return codec.read(request().body(), type);
        }
        if (!media.equals("application/json") && !(media.startsWith("application/") && media.endsWith("+json"))) {
            throw new HttpError(Status.UNSUPPORTED_MEDIA_TYPE, "send Content-Type: application/json");
        }
        return router.json.read(request().body(), type);
    }

    /** Runs the constraints of a value and throws {@link Invalid} with everything that failed. */
    public <T> T valid(T value, BiConsumer<T, Check> constraints) { return Check.valid(value, constraints); }

    /** The generic type a body parameter needs, for generated code. */
    public static Type type(Class<?> raw, Type... arguments) { return TypeRef.of(raw, arguments).type(); }

    /** Writes a returned value: JSON, unless the client prefers the format of a {@link BodyCodec}. */
    public void json(Object value) {
        String accept = request().headers().first("Accept");
        if (!router.codecs.isEmpty()) response().header("Vary", "Accept");
        if (accept != null && !router.codecs.isEmpty()) {
            double best = Math.max(Accept.quality(accept, "application/json"),
                    Math.max(Accept.quality(accept, "application/*"), Accept.quality(accept, "*/*")));
            BodyCodec chosen = null;
            for (BodyCodec codec : router.codecs) {
                double quality = Accept.quality(accept, codec.mediaType());
                if (quality > 0 && quality > best) {
                    best = quality;
                    chosen = codec;
                }
            }
            if (chosen != null) {
                response().contentType(chosen.mediaType()).body(chosen.write(value));
                return;
            }
        }
        byte[] bytes = router.json.write(value);
        response().contentType("application/json").body(bytes);
    }

    public void text(String value) {
        if (value == null) response().status(Status.NO_CONTENT);
        else response().text(value);
    }

    /** Writes a {@link Sitemap}. */
    public void sitemap(Sitemap pages) { response().contentType("application/xml").body(pages.xml(router.url())); }

    /** The full address of a path of this site, see {@link SiteUrl}. */
    public String url(String path) { return SiteUrl.of(router.url(), path); }

    /** The full address of this request, without its query. */
    public String url() { return SiteUrl.page(router.url(), request().rawPath()); }

    public void noContent() { response().status(Status.NO_CONTENT); }
}
