package io.github.b077as.summer.test;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.RequestScope;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.Headers;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.Method;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.StringJoiner;

/** Sends requests to the application under test, in process or over a real connection. */
public final class TestClient {
    private static final System.Logger LOG = System.getLogger(TestClient.class.getName());
    private static final Json77 JSON = Json77.builder().build();

    private interface Transport {
        TestResponse send(Method method, String target, Headers headers, byte[] body);
    }

    private final Transport transport;

    private final boolean inProcess;

    private TestClient(Transport transport, boolean inProcess) {
        this.transport = transport;
        this.inProcess = inProcess;
    }

    /**
     * A client whose requests come from a logged-in user with these roles, without going through any
     * {@code Authenticator}. Needs {@code summer-security}, and requests in process (no {@code server = true}).
     */
    public TestClient asUser(String id, String... roles) {
        if (!inProcess) throw new IllegalStateException("asUser works in process only: over a connection, send real credentials");
        var user = io.github.b077as.summer.security.User.of(id, roles);
        Transport plain = transport;
        return new TestClient((method, target, headers, body) -> {
            TestResponse[] response = new TestResponse[1];
            try {
                io.github.b077as.summer.security.Auth.as(user, () -> response[0] = plain.send(method, target, headers, body));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return response[0];
        }, true);
    }

    /** Hands requests to the application's handler: no socket, no parsing. */
    public static TestClient to(Container app) { return inProcess(app.get(Handler.class)); }

    /** As {@link #to(Container)}, for one of the application's further sites. */
    public static TestClient to(Container app, String site) {
        return inProcess(app.get(io.github.b077as.summer.starter.WebServer.class).handler(site));
    }

    private static TestClient inProcess(Handler handler) {
        Handler scoped = exchange -> {
            try {
                RequestScope.run(() -> handler.handle(exchange));
            } catch (Exception e) {
                // the client sees the same bare 500 as in production; the test output should say why
                LOG.log(System.Logger.Level.ERROR, "the handler failed for " + exchange.request(), e);
                throw e;
            }
        };
        return new TestClient((method, target, headers, body) -> {
            InProcess.Call call = InProcess.request(method, target).body(body);
            for (int i = 0; i < headers.size(); i++) call.header(headers.nameAt(i), headers.valueAt(i));
            InProcess.Result result = call.send(scoped);
            return new TestResponse(result.status(), result.headers(), result.body());
        }, true);
    }

    /** Talks to a server on this machine. */
    public static TestClient to(int port) {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();
        return new TestClient((method, target, headers, body) -> {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + target))
                    .timeout(Duration.ofSeconds(30))
                    .method(method.name(), body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
            for (int i = 0; i < headers.size(); i++) {
                if (!headers.nameAt(i).equals("host")) request.header(headers.nameAt(i), headers.valueAt(i));
            }
            try {
                HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                Headers received = new Headers();
                response.headers().map().forEach((name, values) -> values.forEach(value -> received.add(name, value)));
                return new TestResponse(response.statusCode(), received, response.body());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }, false);
    }

    public Request get(String target) { return request(Method.GET, target); }

    public Request post(String target) { return request(Method.POST, target); }

    public Request put(String target) { return request(Method.PUT, target); }

    public Request patch(String target) { return request(Method.PATCH, target); }

    public Request delete(String target) { return request(Method.DELETE, target); }

    public Request request(Method method, String target) { return new Request(method, target); }

    /** A request being built. */
    public final class Request {
        private final Method method;
        private final String target;
        private final Headers headers = new Headers();
        private byte[] body = new byte[0];

        private Request(Method method, String target) {
            this.method = method;
            this.target = target;
        }

        public Request header(String name, String value) {
            headers.add(name, value);
            return this;
        }

        public Request cookie(String name, String value) { return header("Cookie", name + "=" + value); }

        public Request body(String contentType, byte[] content) {
            headers.set("Content-Type", contentType);
            body = content;
            return this;
        }

        /** A string is sent as it is; anything else is written as JSON. */
        public Request json(Object value) {
            return body("application/json", value instanceof String text ? text.getBytes(StandardCharsets.UTF_8) : JSON.writeBytes(value));
        }

        /** An {@code application/x-www-form-urlencoded} body. */
        public Request form(Map<String, String> fields) {
            StringJoiner out = new StringJoiner("&");
            fields.forEach((k, v) -> out.add(URLEncoder.encode(k, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8)));
            return body("application/x-www-form-urlencoded", out.toString().getBytes(StandardCharsets.UTF_8));
        }

        public TestResponse send() { return transport.send(method, target, headers, body); }
    }
}
