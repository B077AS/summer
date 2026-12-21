package io.github.b077as.summer.web;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.Status;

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

    private record Endpoint(List<String> variables, Route route) { }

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
    private final StaticFiles files;
    final JsonCodec json;

    /**
     * @param codec    a replacement for json77, if the application has one
     * @param mapper   the application's own {@code Json77}, if it provides one
     * @param filters  run around every request, in this order
     * @param codecs   body formats besides JSON
     * @param settings the {@code json77.*} properties, used to build one otherwise
     * @param web      the {@code web.*} properties
     */
    public Router(Optional<JsonCodec> codec, Optional<Json77> mapper, List<Filter> filters, List<BodyCodec> codecs,
                  Map<String, String> settings, Map<String, String> web) {
        this.filters = List.copyOf(filters);
        this.codecs = List.copyOf(codecs);
        this.options = WebOptions.of(web);
        this.files = options.staticDirectory() == null ? null : new StaticFiles(options.staticDirectory(), options.staticCache());
        this.json = codec.orElseGet(() -> new Json77Codec(mapper.orElseGet(() -> Json77.builder().settings(settings).build())));
    }

    public void add(Method method, String path, Route route) {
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
        if (node.endpoints.put(method, new Endpoint(List.copyOf(variables), route)) != null) {
            throw new IllegalStateException("two routes for " + method + " " + path);
        }
    }

    /** A WebSocket endpoint at {@code path}. */
    public void socket(String path, SocketHandler handler) {
        add(Method.GET, path, call -> call.response().webSocket(handler));
    }

    public <E extends Exception> void onError(Class<E> type, ErrorRoute<E> route) {
        if (catches.put(type, (thrown, call) -> route.handle(type.cast(thrown), call)) != null) {
            throw new IllegalStateException("two handlers for " + type.getName());
        }
    }

    @Override public void handle(Exchange exchange) throws Exception {
        if (Cors.handle(options, exchange)) return;   // a preflight carries no credentials, so no filter sees it
        try {
            filter(exchange, 0);
        } catch (Exception e) {
            failed(exchange, e);
        }
        if (options.compression()) Compression.apply(options, exchange);
    }

    private void filter(Exchange exchange, int at) throws Exception {
        if (at < filters.size()) {
            filters.get(at).filter(exchange, () -> filter(exchange, at + 1));
            return;
        }
        try {
            dispatch(exchange);
        } catch (Exception e) {
            failed(exchange, e);
        }
    }

    private void failed(Exchange exchange, Exception thrown) throws Exception {
        ErrorRoute<Exception> route = handlerOf(thrown.getClass());
        if (route == null) {
            if (!(thrown instanceof HttpError e)) throw thrown;
            problem(exchange, e);
            return;
        }
        // whatever body the route had prepared is dropped, and a handler that sets no status does not answer 200
        exchange.response().status(Status.INTERNAL_SERVER_ERROR).body((byte[]) null);
        try {
            route.handle(thrown, new Call(exchange, Map.of(), this));
        } catch (HttpError e) {
            problem(exchange, e);
        } catch (Exception e) {
            if (e != thrown) e.addSuppressed(thrown);
            throw e;
        }
    }

    /** The closest declared superclass. A search for an {@link HttpError} ends at {@code HttpError}. */
    private ErrorRoute<Exception> handlerOf(Class<?> thrown) {
        for (Class<?> type = thrown; type != null; type = type.getSuperclass()) {
            ErrorRoute<Exception> route = catches.get(type);
            if (route != null || type == HttpError.class) return route;
        }
        return null;
    }

    private void dispatch(Exchange exchange) throws Exception {
        String raw = exchange.request().rawPath();
        if (!raw.startsWith("/")) throw new NotFound("no such resource");
        String[] segments = raw.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            segments[i] = Urls.decode(segments[i], false);
            if (segments[i].equals(".") || segments[i].equals("..")) throw new BadRequest("dot segments are not allowed");
        }
        Method method = exchange.request().method() == Method.HEAD ? Method.GET : exchange.request().method();
        List<String> allowed = new ArrayList<>(0);
        List<String> values = new ArrayList<>(2);
        Endpoint endpoint = find(root, segments, 0, method, values, allowed);
        if (endpoint == null) {
            if (allowed.isEmpty()) {
                if (files != null && method == Method.GET && files.serve(exchange, segments)) return;
                throw new NotFound("no such resource");
            }
            exchange.response().setHeader("Allow", String.join(", ", new TreeSet<>(allowed)));
            throw new HttpError(Status.METHOD_NOT_ALLOWED, "method not allowed");
        }
        Map<String, String> variables = new HashMap<>();
        for (int i = 0; i < values.size(); i++) variables.put(endpoint.variables().get(i), values.get(i));
        endpoint.route().handle(new Call(exchange, variables, this));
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
        exchange.response().status(status).contentType("application/problem+json").body(bytes);
    }
}
