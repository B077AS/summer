package io.github.b077as.summer.web;

import io.github.b077as.json.TypeRef;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;

import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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

    Call(Exchange exchange, Map<String, String> path, Router router) {
        this.exchange = exchange;
        this.path = path;
        this.router = router;
    }

    public Request request() { return exchange.request(); }

    public Response response() { return exchange.response(); }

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
    public Client client() {
        Request request = request();
        var proxies = router.options.trustedProxies();
        String address = request.remoteAddress() instanceof InetSocketAddress peer && peer.getAddress() != null
                ? peer.getAddress().getHostAddress() : "";
        String scheme = request.isSecure() ? "https" : "http";
        String host = Optional.ofNullable(request.headers().first("Host")).orElse("");
        if (proxies.isEmpty() || !proxies.contains(request.remoteAddress())) return new Client(address, scheme, host);
        List<String> chain = forwarded("X-Forwarded-For");
        for (int i = chain.size() - 1; i >= 0; i--) {   // each proxy appends, so only the right end can be believed
            String hop = chain.get(i);
            if (!io.github.b077as.summer.http.CidrSet.isAddress(hop)) break;
            address = hop;
            if (!proxies.containsAddress(hop)) break;
        }
        List<String> protocols = forwarded("X-Forwarded-Proto");
        if (!protocols.isEmpty()) {
            String last = protocols.getLast().toLowerCase(Locale.ROOT);
            if (last.equals("http") || last.equals("https")) scheme = last;
        }
        List<String> hosts = forwarded("X-Forwarded-Host");
        if (!hosts.isEmpty() && hosts.getLast().matches("[A-Za-z0-9.\\-:\\[\\]]{1,255}")) host = hosts.getLast();
        return new Client(address, scheme, host);
    }

    private List<String> forwarded(String header) {
        List<String> out = new ArrayList<>();
        for (String line : request().headers().all(header)) {
            for (String item : line.split(",")) if (!item.isBlank()) out.add(item.strip());
        }
        return out;
    }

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
        boolean crossSite = "cross-site".equalsIgnoreCase(request().headers().first("Sec-Fetch-Site"));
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
            return form = Multipart.parse(request().headers().first("Content-Type"), request().body(), router.options.maxFormParts());
        }
        if (media.equals("application/x-www-form-urlencoded")) {
            refuseOtherSites();
            var fields = Urls.query(new String(request().body(), StandardCharsets.UTF_8));
            if (fields.size() > router.options.maxFormParts()) throw new BadRequest("too many form fields");
            return form = new Form(fields, Map.of());
        }
        throw new HttpError(Status.UNSUPPORTED_MEDIA_TYPE, "send a form");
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
            if (media.equals("text/plain")) refuseOtherSites();
            return codec.read(request().body(), type);
        }
        if (!media.equals("application/json") && !(media.startsWith("application/") && media.endsWith("+json"))) {
            throw new HttpError(Status.UNSUPPORTED_MEDIA_TYPE, "send Content-Type: application/json");
        }
        return router.json.read(request().body(), type);
    }

    /** Runs the constraints of a value and throws {@link Invalid} with everything that failed. */
    public <T> T valid(T value, BiConsumer<T, Check> constraints) {
        Check check = new Check();
        constraints.accept(value, check);
        check.done();
        return value;
    }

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

    public void noContent() { response().status(Status.NO_CONTENT); }
}
