package io.github.b077as.summer.web;

import io.github.b077as.json.TypeRef;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.http.Status;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** One matched request: what generated route code reads its arguments from and writes its result to. */
public final class Call {
    private final Exchange exchange;
    private final Map<String, String> path;
    private final JsonCodec json;
    private Map<String, List<String>> query;

    Call(Exchange exchange, Map<String, String> path, JsonCodec json) {
        this.exchange = exchange;
        this.path = path;
        this.json = json;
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

    /**
     * The JSON body. The content type is required: a form on another site cannot send {@code application/json} without
     * the browser asking permission first.
     */
    public Object body(Type type) {
        String contentType = request().headers().first("Content-Type");
        String media = contentType == null ? "" : contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        if (!media.equals("application/json") && !(media.startsWith("application/") && media.endsWith("+json"))) {
            throw new HttpError(Status.UNSUPPORTED_MEDIA_TYPE, "send Content-Type: application/json");
        }
        return json.read(request().body(), type);
    }

    /** The generic type a body parameter needs, for generated code. */
    public static Type type(Class<?> raw, Type... arguments) { return TypeRef.of(raw, arguments).type(); }

    public void json(Object value) {
        byte[] bytes = json.write(value);
        response().contentType("application/json").body(bytes);
    }

    public void text(String value) {
        if (value == null) response().status(Status.NO_CONTENT);
        else response().text(value);
    }

    public void noContent() { response().status(Status.NO_CONTENT); }
}
