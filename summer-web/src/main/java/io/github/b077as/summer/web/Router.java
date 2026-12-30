package io.github.b077as.summer.web;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.http.BodyException;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.Headers;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.Status;

import java.io.UncheckedIOException;
import java.util.Set;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Matches a request to a route, segment by segment; a fixed segment wins over a variable. The application's wiring creates
 * one and fills it with the routes of every {@link Controller}. Paths are never normalized: {@code .} and {@code ..} are refused.
 */
public final class Router implements Handler {
    private static final System.Logger LOG = System.getLogger(Router.class.getName());

    /** The body of a route. */
    @FunctionalInterface
    public interface Route {
        void handle(Call call) throws Exception;
    }

    /** The body of a {@link Catch} method. */
    @FunctionalInterface
    public interface ErrorRoute<E extends Exception> {
        void handle(E thrown, Call call) throws Exception;
    }

    /** What a message on a socket asks for. */
    @FunctionalInterface
    public interface Action {
        void run() throws Exception;
    }

    /** {@code maxBody}: 0 if the route says nothing about it. */
    private record Endpoint(String path, List<String> variables, Access access, long maxBody, Route route) { }

    private static final class Node {
        final Map<String, Node> fixed = new HashMap<>();
        Node variable;
        final Map<Method, Endpoint> endpoints = new EnumMap<>(Method.class);
    }

    private final Node root = new Node();
    private final Map<Class<?>, ErrorRoute<Exception>> catches = new HashMap<>();
    private final List<Filter> filters;
    final List<BodyCodec> codecs;
    final WebOptions options;
    private StaticFiles files;   // set before the first request
    final JsonCodec json;
    private final Guard guard;   // null without summer-security
    private String site = "";

    /**
     * @param codec    a replacement for json77, if the application has one
     * @param mapper   the application's own {@code Json77}, if it provides one
     * @param filters  run around every request, in this order
     * @param codecs   body formats besides JSON
     * @param guard    decides who may call what, if the application has one
     * @param settings the {@code json77.*} properties, used to build one otherwise
     * @param web      the {@code web.*} properties
     */
    public Router(Optional<JsonCodec> codec, Optional<Json77> mapper, List<Filter> filters, List<BodyCodec> codecs,
                  Optional<Guard> guard, Map<String, String> settings, Map<String, String> web) {
        this.filters = List.copyOf(filters);
        this.guard = guard.orElse(null);
        this.codecs = List.copyOf(codecs);
        this.options = WebOptions.of(web);
        this.files = options.staticDirectory() == null ? null : new StaticFiles(options.staticDirectory(), options.staticCache());
        this.json = codec.orElseGet(() -> new Json77Codec(mapper.orElseGet(() -> Json77.builder().settings(settings).build())));
    }

    /** For the generated wiring, before any route: this router serves a {@link Site}. */
    public void site(String name) {
        this.site = name;
        if (guard != null) guard.site(name);
    }

    /**
     * For the generated wiring, after {@link #site}: serves the folder {@code static} of the application, or {@code static/blog}
     * for the site {@code blog}, unless {@code web.static.dir} says something else.
     *
     * @param application its generated class; a library that has such a folder too does not publish it
     * @param sites       every further site: their folders are not the main one's
     */
    public void files(Class<?> application, String... sites) {
        files(application.getClassLoader(), application.getName(), List.of(sites));
    }

    void files(ClassLoader loader, String application, List<String> sites) {
        if (options.staticFolder() != null) {
            files = StaticFiles.inside(loader, options.staticFolder(), options.staticCache());
        } else if (options.staticDefault()) {
            files = site.isEmpty() ? StaticFiles.standard(loader, application, "static", sites, options.staticCache())
                    : StaticFiles.standard(loader, application, "static/" + site, List.of(), options.staticCache());
        }
    }

    /** The public address of this site. For generated code, which asks before it adds a route that needs one: the start then fails, not the page. */
    public String url() {
        if (options.url() != null) return options.url();
        String property = site.isEmpty() ? "web.url" : "web.sites." + site + ".url";
        throw new IllegalStateException("set " + property + " to the public address of the site, such as https://example.com: "
                + "<sm-seo>, url() and a Sitemap write full addresses");
    }

    public void add(Method method, String path, Route route) {
        add(method, path, Access.UNSAID, route);
    }

    public void add(Method method, String path, Access access, Route route) { add(method, path, access, 0, route); }

    /** @param maxBody see {@link MaxBody}; 0 for the server's own limit */
    public void add(Method method, String path, Access access, long maxBody, Route route) {
        // without a guard nothing would enforce it: refusing to start is better than serving it open
        if (guard == null && (access.login() || !access.roles().isEmpty() || !access.permission().isEmpty() || access.limit() != null)) {
            throw new IllegalStateException(method + " " + path + " restricts its callers, and nothing enforces that: @Use(Security.class)");
        }
        options.uploads().fits(maxBody);
        Node node = root;
        List<String> variables = new ArrayList<>();
        for (String segment : path.substring(1).split("/", -1)) {
            if (segment.startsWith("{") && segment.endsWith("}")) {
                variables.add(segment.substring(1, segment.length() - 1));
                if (node.variable == null) node.variable = new Node();
                node = node.variable;
            } else {
                node = node.fixed.computeIfAbsent(segment, k -> new Node());
            }
        }
        if (node.endpoints.put(method, new Endpoint(path, List.copyOf(variables), access, maxBody, route)) != null) {
            throw new IllegalStateException("two routes for " + method + " " + path);
        }
        if (guard == null) return;
        if (site.isEmpty()) {
            guard.declare(method, path, access);
            return;
        }
        try {
            CurrentSite.in(site, () -> {
                guard.declare(method, path, access);
                return null;
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A WebSocket endpoint at {@code path}. */
    public void socket(String path, SocketHandler handler) {
        socket(path, Access.UNSAID, handler);
    }

    /** As {@link #socket(String, SocketHandler)}; {@code access} is checked on the opening request. */
    public void socket(String path, Access access, SocketHandler handler) {
        if (handler instanceof JsonSocket<?> typed) typed.codec(json);
        add(Method.GET, path, access, call -> call.response().webSocket(guard == null ? handler
                : guard.protect(handler, call.request(), access, segments(call.request()))));
    }

    /**
     * Runs what a message on an open socket asks for, once the {@link Guard} allows it.
     *
     * @param access null if whoever could open the socket may do it
     * @param path   what the path rules are applied to: a STOMP destination, or the path of the socket
     * @param what   how a refusal is reported
     */
    public void message(Access access, String path, String what, Action action) throws Exception {
        if (guard == null) {
            action.run();
            return;
        }
        CurrentSite.in(site, () -> {
            try {
                if (access != null) guard.check(access, path.substring(1).split("/", -1));
                action.run();
            } catch (Forbidden refused) {
                guard.refused(what);
                throw refused;
            }
            return null;
        });
    }

    public <E extends Exception> void onError(Class<E> type, ErrorRoute<E> route) {
        if (catches.put(type, (thrown, call) -> route.handle(type.cast(thrown), call)) != null) {
            throw new IllegalStateException("two handlers for " + type.getName());
        }
    }

    /** Whoever may not call the route is refused before its body is read. */
    @Override public long maxBodyBytes(Request head) {
        try {
            Endpoint endpoint = find(root, segments(head), 0, head.method(), new ArrayList<>(2), new ArrayList<>(0));
            return endpoint == null ? 0 : endpoint.maxBody();
        } catch (HttpError malformed) {
            return 0;
        }
    }

    @Override public void handle(Exchange exchange) throws Exception {
        if (site.isEmpty() && !options.credentials()) {
            serve(exchange);
            return;
        }
        CurrentSite.serving(site, options.credentials() ? options.origins() : Set.of(), () -> {
            serve(exchange);
            return null;
        });
    }

    private void serve(Exchange exchange) throws Exception {
        if (Cors.handle(options, exchange)) return;   // a preflight carries no credentials, so no filter sees it
        List<ErrorRoute<?>> asked = new ArrayList<>(0);
        try {
            if (guard == null) {
                filter(exchange, 0, asked);
            } else {
                guard.around(exchange, segments(exchange.request()), () -> filter(exchange, 0, asked));
            }
        } catch (Exception e) {
            try {
                failed(exchange, e, asked);
            } catch (Exception unexpected) {
                broke(exchange, unexpected);
            }
        }
        if (options.compression()) Compression.apply(options, exchange);
    }

    private void filter(Exchange exchange, int at, List<ErrorRoute<?>> asked) throws Exception {
        if (at < filters.size()) {
            filters.get(at).filter(exchange, () -> filter(exchange, at + 1, asked));
            return;
        }
        try {
            dispatch(exchange);
        } catch (Exception e) {
            failed(exchange, e, asked);
        }
    }

    /**
     * Answers with the {@link Catch} method for what was thrown, or with problem details for an {@link HttpError}. Anything
     * else is thrown on, for the filters to see.
     *
     * @param asked the handlers that threw: what comes of them is for another one, so this ends
     */
    private void failed(Exchange exchange, Exception thrown, List<ErrorRoute<?>> asked) throws Exception {
        Throwable cause = thrown instanceof UncheckedIOException ? thrown.getCause() : thrown;
        if (cause instanceof BodyException broken) thrown = new HttpError(Status.of(broken.status()), broken.getMessage());
        ErrorRoute<Exception> route = handlerOf(thrown.getClass(), asked);
        if (route == null) {
            if (!(thrown instanceof HttpError e)) throw thrown;
            problem(exchange, e);
            return;
        }
        // whatever body the route had prepared is dropped, and a handler that sets no status does not answer 200
        Response response = exchange.response();
        response.status(Status.INTERNAL_SERVER_ERROR).body((byte[]) null);
        try {
            route.handle(thrown, new Call(exchange, Map.of(), this));
        } catch (Exception e) {
            // thrown again, or turned into another exception: answered as if a route had thrown it
            asked.add(route);
            if (e != thrown && !(e instanceof HttpError)) e.addSuppressed(thrown);
            failed(exchange, e, asked);
            return;
        }
        // Retry-After and the like belong to the answer whoever writes it
        if (thrown instanceof HttpError e) {
            e.headers().forEach((name, value) -> {
                if (!response.headers().contains(name)) response.setHeader(name, value);
            });
        }
    }

    /**
     * The 500 for an exception that nothing answers. The client learns only that something went wrong; what the route had
     * set on the response is dropped, but not what lets a page of another origin read the answer.
     */
    private void broke(Exchange exchange, Exception e) throws Exception {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof BodyException) throw e;       // the client's doing: the server answers with its status
        }
        LOG.log(System.Logger.Level.WARNING, "handler failed for " + exchange.request() + ": " + e, e);
        Response response = exchange.response();
        Headers headers = response.headers();
        for (int i = headers.size() - 1; i >= 0; i--) {
            if (i >= headers.size()) continue;            // a name that stood twice took two away
            String name = headers.nameAt(i);
            if (!name.regionMatches(true, 0, "Access-Control-", 0, 15) && !name.equalsIgnoreCase("Vary")) headers.remove(name);
        }
        response.setHeader("X-Content-Type-Options", "nosniff");
        problem(exchange, new HttpError(Status.INTERNAL_SERVER_ERROR, "something went wrong"));
    }

    /** The closest declared superclass. A search for an {@link HttpError} ends at {@code HttpError}. */
    private ErrorRoute<Exception> handlerOf(Class<?> thrown, List<ErrorRoute<?>> asked) {
        for (Class<?> type = thrown; type != null; type = type.getSuperclass()) {
            ErrorRoute<Exception> route = catches.get(type);
            if (route != null && !asked.contains(route)) return route;
            if (type == HttpError.class) return null;
        }
        return null;
    }

    private static String[] segments(Request request) {
        String raw = request.rawPath();
        if (!raw.startsWith("/")) throw new NotFound("no such resource");
        String[] segments = raw.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            segments[i] = Urls.decode(segments[i], false);
            if (segments[i].equals(".") || segments[i].equals("..")) throw new BadRequest("dot segments are not allowed");
        }
        return segments;
    }

    private void dispatch(Exchange exchange) throws Exception {
        String[] segments = segments(exchange.request());
        Method method = exchange.request().method() == Method.HEAD ? Method.GET : exchange.request().method();
        List<String> allowed = new ArrayList<>(0);
        List<String> values = new ArrayList<>(2);
        Endpoint endpoint = find(root, segments, 0, method, values, allowed);
        if (endpoint == null) {
            if (files != null && method == Method.GET && file(exchange, segments, allowed.isEmpty())) return;
            if (allowed.isEmpty()) {
                // without web.spa this was asked already, before looking for the file
                if (options.spa() && guard != null) guard.check(Access.UNSAID, segments);
                throw new NotFound("no such resource");
            }
            exchange.response().setHeader("Allow", String.join(", ", new TreeSet<>(allowed)));
            throw new HttpError(Status.METHOD_NOT_ALLOWED, "method not allowed");
        }
        Map<String, String> variables = new HashMap<>();
        for (int i = 0; i < values.size(); i++) variables.put(endpoint.variables().get(i), values.get(i));
        if (guard != null) guard.check(endpoint.access(), segments);
        exchange.request().route(endpoint.path());
        // the server's limit is another one, and requests in process have none
        if (endpoint.maxBody() > 0 && !exchange.request().isStreamed() && exchange.request().body().length > endpoint.maxBody()) {
            throw new HttpError(Status.CONTENT_TOO_LARGE, "body too large");
        }
        Call call = new Call(exchange, variables, this);
        try {
            endpoint.route().handle(call);
        } finally {
            call.end();
        }
    }

    /**
     * Answers with a static file where no route is. With {@code web.spa} these files are the application's public front end,
     * and a browser that opens one of its addresses gets {@code index.html}, also where only a POST route is.
     *
     * @param unrouted no method has a route here
     */
    private boolean file(Exchange exchange, String[] segments, boolean unrouted) throws Exception {
        boolean spa = options.spa();
        boolean page = spa && opensAPage(exchange.request(), segments);
        if (!unrouted && !page) return false;
        // before looking for the file, so a stranger does not learn which ones exist
        if (guard != null) guard.checkFile(segments, spa);
        if (unrouted && files.serve(exchange, segments, guard, options)) return true;
        if (!page || !files.serve(exchange, new String[] {"index.html"}, guard, options)) return false;
        exchange.response().header("Vary", "Accept");
        return true;
    }

    /** A browser going to an address, not a script asking for data or a file. */
    private static boolean opensAPage(Request request, String[] segments) {
        String accept = request.headers().first("Accept");
        return accept != null && accept.contains("text/html") && segments[segments.length - 1].indexOf('.') < 0;
    }

    private static Endpoint find(Node node, String[] segments, int at, Method method, List<String> values, List<String> allowed) {
        if (at == segments.length) {
            Endpoint here = node.endpoints.get(method);
            if (here == null) node.endpoints.keySet().forEach(m -> allowed.add(m.name()));
            return here;
        }
        Node next = node.fixed.get(segments[at]);
        if (next != null) {
            Endpoint found = find(next, segments, at + 1, method, values, allowed);
            if (found != null) return found;
        }
        if (node.variable != null && !segments[at].isEmpty()) {
            values.add(segments[at]);
            Endpoint found = find(node.variable, segments, at + 1, method, values, allowed);
            if (found != null) return found;
            values.removeLast();
        }
        return null;
    }

    /** RFC 9457 problem details. */
    private void problem(Exchange exchange, HttpError error) {
        Status status = error.status();
        String detail = error.getMessage();
        Invalid invalid = error instanceof Invalid i ? i : null;
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("status", status.code());
        body.put("detail", detail);
        if (invalid != null) body.put("errors", invalid.violations());
        byte[] bytes = json.write(body);
        error.headers().forEach(exchange.response()::setHeader);
        exchange.response().status(status).contentType("application/problem+json").body(bytes);
    }
}
