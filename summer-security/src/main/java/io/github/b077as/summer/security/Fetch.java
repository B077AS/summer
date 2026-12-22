package io.github.b077as.summer.security;

import io.github.b077as.json.Json77;
import io.github.b077as.json.TypeRef;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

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
        boolean local = host != null && (host.equals("localhost") || host.startsWith("127.") || host.equals("[::1]"));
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
        HttpRequest request = builder.timeout(TIMEOUT).header("Accept", "application/json").build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) throw new IOException(request.uri() + " answered " + response.statusCode());
            byte[] bytes = body.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException(request.uri() + " sent more than " + MAX_BYTES + " bytes");
            Map<String, Object> object = JSON.read(new String(bytes, StandardCharsets.UTF_8), new TypeRef<Map<String, Object>>() { });
            if (object == null) throw new IOException(request.uri() + " sent no object");
            return object;
        }
    }

    /** The issuer's discovery document, which has to say it is that issuer's. */
    Map<String, Object> discover(String issuer) throws IOException, InterruptedException {
        String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        Map<String, Object> found = get(base + "/.well-known/openid-configuration");
        if (!issuer.equals(found.get("issuer"))) throw new IOException("the discovery document is not this issuer's");
        return found;
    }
}
