package io.github.b077as.summer.security;

import io.github.b077as.json.Json77;
import io.github.b077as.json.TypeRef;

import java.io.IOException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * How an issuer is talked to: over https (localhost excepted), without following redirects, with a time limit and a limit
 * on the size of the answer.
 */
final class Fetch {
    private static final int MAX_BYTES = 256 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Json77 JSON = Json77.builder().build();

    private final boolean plainHttp;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();

    Fetch(boolean plainHttp) { this.plainHttp = plainHttp; }

    /** The address, if it is one that may be used. */
    URI safe(String address) {
        URI uri = URI.create(address);
        String host = uri.getHost();
        boolean local = host != null && (host.equals("localhost") || host.matches("127(\\.\\d{1,3}){3}") || host.equals("[::1]"));
        if (host == null || uri.getUserInfo() != null
                || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()) && (local || plainHttp))) {
            throw new IllegalArgumentException("an issuer is talked to over https: " + address);
        }
        return uri;
    }

    Map<String, Object> get(String address) throws IOException, InterruptedException {
        return send(HttpRequest.newBuilder(safe(address)));
    }

    Map<String, Object> send(HttpRequest.Builder builder) throws IOException, InterruptedException {
        HttpRequest request = builder.header("Accept", "application/json").build();
        // HttpRequest.timeout stops counting when the headers arrive, and an answer that never ends would hold the caller, and
        // whoever waits for the same keys, for ever: the deadline is on the whole exchange
        CompletableFuture<HttpResponse<byte[]>> call = client.sendAsync(request,
                HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_BYTES));
        HttpResponse<byte[]> response;
        try {
            response = call.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new IOException(request.uri() + " did not answer completely within " + TIMEOUT.toSeconds() + " seconds");
        } catch (ExecutionException e) {
            throw new IOException(request.uri() + ": " + e.getCause().getMessage(), e.getCause());
        } catch (InterruptedException e) {
            call.cancel(true);
            throw e;
        }
        if (response.statusCode() != 200) throw new IOException(request.uri() + " answered " + response.statusCode());
        Map<String, Object> object;
        try {
            object = JSON.read(new String(response.body(), StandardCharsets.UTF_8), new TypeRef<Map<String, Object>>() { });
        } catch (RuntimeException e) {   // a page about maintenance, say
            throw new IOException(request.uri() + " sent no JSON object", e);
        }
        if (object == null) throw new IOException(request.uri() + " sent no object");
        return object;
    }

    /** The issuer's discovery document, which has to say it is that issuer's. */
    Map<String, Object> discover(String issuer) throws IOException, InterruptedException {
        String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        Map<String, Object> found = get(base + "/.well-known/openid-configuration");
        if (!issuer.equals(found.get("issuer"))) throw new IOException("the discovery document is not this issuer's");
        return found;
    }
}
