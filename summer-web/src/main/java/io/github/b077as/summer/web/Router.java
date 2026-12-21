package io.github.b077as.summer.web;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Status;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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

    private record Endpoint(List<String> variables, Route route) { }

    private static final class Node {
        final Map<String, Node> fixed = new HashMap<>();
        Node variable;
        final Map<Method, Endpoint> endpoints = new EnumMap<>(Method.class);
    }

    private final Node root = new Node();
    private final JsonCodec json;

    /**
     * @param codec    a replacement for json77, if the application has one
     * @param mapper   the application's own {@code Json77}, if it provides one
     * @param settings the {@code json77.*} properties, used to build one otherwise
     */
    public Router(Optional<JsonCodec> codec, Optional<Json77> mapper, Map<String, String> settings) {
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

    @Override public void handle(Exchange exchange) throws Exception {
        try {
            dispatch(exchange);
        } catch (HttpError e) {
            problem(exchange, e.status(), e.getMessage());
        }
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
        Set<String> allowed = new TreeSet<>();
        List<String> values = new ArrayList<>(2);
        Endpoint endpoint = find(root, segments, 0, method, values, allowed);
        if (endpoint == null) {
            if (allowed.isEmpty()) throw new NotFound("no such resource");
            exchange.response().setHeader("Allow", String.join(", ", allowed));
            problem(exchange, Status.METHOD_NOT_ALLOWED, "method not allowed");
            return;
        }
        Map<String, String> variables = new HashMap<>();
        for (int i = 0; i < values.size(); i++) variables.put(endpoint.variables().get(i), values.get(i));
        endpoint.route().handle(new Call(exchange, variables, json));
    }

    private static Endpoint find(Node node, String[] segments, int at, Method method, List<String> values, Set<String> allowed) {
        if (at == segments.length) {
            node.endpoints.keySet().forEach(m -> allowed.add(m.name()));
            return node.endpoints.get(method);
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
    private void problem(Exchange exchange, Status status, String detail) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("status", status.code());
        body.put("detail", detail);
        byte[] bytes = json.write(body);
        exchange.response().status(status).contentType("application/problem+json").body(bytes);
    }
}
