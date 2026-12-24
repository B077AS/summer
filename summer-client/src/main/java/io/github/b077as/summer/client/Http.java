package io.github.b077as.summer.client;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Headers;
import io.github.b077as.summer.web.JsonCodec;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Objects;

/**
 * A client for one service. Declare one per service and name it after the service:
 *
 * <pre>{@code
 * @Provide static Http github() {
 *     return Http.to("https://api.github.com").header("accept", "application/vnd.github+json").build();
 * }
 * ...
 * Repo repo = github.get("/repos/octocat/hello-world").send().json(Repo.class);
 * }</pre>
 * <p>
 * A client built while components are being wired uses the application's {@link Transport.Factory} and {@link JsonCodec}
 * components ({@code @Use(OkHttpTransport.class)}, {@code @Use(JacksonCodec.class)}); {@code transport(...)} and
 * {@code json(...)} override them. One built later, inside a request for example, gets the JDK's client and json77.
 * <p>
 * Calls block, which is what a virtual thread is for. Redirects are not followed, so credentials never travel to a host
 * that was not named here; a path cannot change the host either, nor leave the base path through "..".
 */
public final class Http implements AutoCloseable {
    private final URI base;
    private final Headers defaults;
    private final Duration timeout;
    private final int maxResponseBytes;
    private final JsonCodec json;
    private final Transport transport;

    private Http(Builder b, Transport transport) {
        base = b.base;
        defaults = b.headers;
        timeout = b.timeout;
        maxResponseBytes = b.maxResponseBytes;
        json = b.json != null ? b.json : Container.current(JsonCodec.class).orElseGet(Http::json77);
        this.transport = transport;
    }

    /** @param baseUrl scheme, host and optionally a path that every call starts with */
    public static Builder to(String baseUrl) {
        URI uri = URI.create(baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        String scheme = uri.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("a base URL is http(s)://host[:port][/path]: " + baseUrl);
        }
        return new Builder(uri);
    }

    public Call get(String path) { return new Call("GET", path); }

    public Call head(String path) { return new Call("HEAD", path); }

    public Call post(String path) { return new Call("POST", path); }

    public Call put(String path) { return new Call("PUT", path); }

    public Call patch(String path) { return new Call("PATCH", path); }

    public Call delete(String path) { return new Call("DELETE", path); }

    @Override
    public void close() {
        transport.close();
    }

    public static final class Builder {
        private final URI base;
        private final Headers headers = new Headers();
        private Transport.Factory factory;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration timeout = Duration.ofSeconds(30);
        private int maxResponseBytes = 10 << 20;
        private Version version = Version.AUTO;
        private KeyStore trusted;
        private KeyStore identity;
        private char[] identityPassword;
        private JsonCodec json;

        private Builder(URI base) {
            this.base = base;
        }

        /** Sent with every call. */
        public Builder header(String name, String value) {
            headers.add(name, checked(name, value));
            return this;
        }

        public Builder transport(Transport.Factory factory) {
            this.factory = Objects.requireNonNull(factory);
            return this;
        }

        public Builder version(Version version) {
            this.version = Objects.requireNonNull(version);
            return this;
        }

        public Builder connectTimeout(Duration d) {
            connectTimeout = positive(d);
            return this;
        }

        /** For the whole call, the response body included. */
        public Builder timeout(Duration d) {
            timeout = positive(d);
            return this;
        }

        public Builder maxResponseBytes(int max) {
            if (max <= 0) throw new IllegalArgumentException("must be positive");
            maxResponseBytes = max;
            return this;
        }

        /** Accept only servers whose certificate these vouch for, instead of the JDK's list. */
        public Builder trust(KeyStore certificates) {
            trusted = certificates;
            return this;
        }

        /** The certificate this client shows to a server that asks for one (mutual TLS). */
        public Builder identity(KeyStore keys, char[] password) {
            identity = keys;
            identityPassword = password.clone();
            return this;
        }

        public Builder json(JsonCodec codec) {
            json = codec;
            return this;
        }

        public Http build() {
            SSLContext tls = null;
            X509TrustManager trust = null;
            if (trusted != null || identity != null) {
                try {
                    TrustManagerFactory trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                    trusts.init(trusted);                                  // null means the JDK's own list
                    for (TrustManager t : trusts.getTrustManagers()) if (t instanceof X509TrustManager x) trust = x;
                    KeyManager[] keys = null;
                    if (identity != null) {
                        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                        factory.init(identity, identityPassword);
                        keys = factory.getKeyManagers();
                    }
                    tls = SSLContext.getInstance("TLS");
                    tls.init(keys, trusts.getTrustManagers(), null);
                } catch (GeneralSecurityException e) {
                    throw new IllegalArgumentException("unusable key store: " + e.getMessage(), e);
                }
            }
            Transport.Factory chosen = factory != null ? factory
                    : Container.current(Transport.Factory.class).orElse(JdkTransport::new);
            return new Http(this, chosen.create(new Transport.Settings(connectTimeout, version, tls, trust)));
        }

        private static Duration positive(Duration d) {
            if (d.isNegative() || d.isZero()) throw new IllegalArgumentException("must be positive: " + d);
            return d;
        }
    }

    /** One request, built and then sent. */
    public final class Call {
        private final String method;
        private final StringBuilder target;
        private final Headers headers = new Headers();
        private byte[] body;
        private Duration within = timeout;
        private boolean query;

        private Call(String method, String path) {
            // "//other.host" or "@other.host" would make the request go somewhere else
            if (!path.startsWith("/") || path.startsWith("//") || path.indexOf('?') >= 0 || path.indexOf('#') >= 0) {
                throw new IllegalArgumentException("a path starts with one slash and has no query or fragment: " + path);
            }
            this.method = method;
            this.target = new StringBuilder(ascii(base.toString())).append(ascii(stays(path)));
            for (int i = 0; i < defaults.size(); i++) headers.add(defaults.nameAt(i), defaults.valueAt(i));
        }

        /** A query parameter; name and value are encoded. */
        public Call query(String name, Object value) {
            target.append(query ? '&' : '?').append(URLEncoder.encode(name, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(String.valueOf(value), StandardCharsets.UTF_8));
            query = true;
            return this;
        }

        public Call header(String name, String value) {
            headers.set(name, checked(name, value));
            return this;
        }

        public Call json(Object value) {
            headers.set("content-type", "application/json");
            body = json.write(value);
            return this;
        }

        public Call body(byte[] bytes, String contentType) {
            headers.set("content-type", checked("content-type", contentType));
            body = bytes.clone();
            return this;
        }

        public Call timeout(Duration d) {
            within = Builder.positive(d);
            return this;
        }

        /**
         * @return whatever the server answered, errors included
         * @throws UncheckedIOException when there is no answer: no connection, a timeout, a response over the limit
         */
        public Reply send() {
            Transport.Sent sent = new Transport.Sent(method, URI.create(target.toString()), headers, body, within, maxResponseBytes);
            try {
                return new Reply(transport.exchange(sent), json);
            } catch (IOException e) {
                throw new UncheckedIOException(method + " " + base.getHost() + ": " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new UncheckedIOException(new IOException("interrupted", e));
            }
        }
    }

    /**
     * Some transports resolve ".." and the rest leave it to the server, so a path with an id from outside in it could reach
     * something else. Refused however it is spelled, "%2e", "%2f" and "..;x" included.
     */
    private static String stays(String path) {
        String plain = path.replace("%2e", ".").replace("%2E", ".").replace("%2f", "/").replace("%2F", "/")
                .replace("%5c", "/").replace("%5C", "/");
        for (String segment : plain.split("/", -1)) {
            int end = segment.indexOf(';');
            String name = end < 0 ? segment : segment.substring(0, end);
            if (name.equals(".") || name.equals("..")) throw new IllegalArgumentException("dot segments are not allowed: " + path);
        }
        return path;
    }

    /** What is not ASCII as percent-encoded UTF-8, here and not by the transport: one of them sent it as "?". */
    private static String ascii(String s) {
        if (s.chars().allMatch(c -> c < 0x80)) return s;
        StringBuilder out = new StringBuilder(s.length() + 32);
        s.codePoints().forEach(c -> {
            if (c < 0x80) out.append((char) c);
            else out.append(URLEncoder.encode(Character.toString(c), StandardCharsets.UTF_8));
        });
        return out.toString();
    }

    private static String checked(String name, String value) {
        if (name.isEmpty() || !name.chars().allMatch(c -> c > 0x20 && c < 0x7f && "\"(),/:;<=>?@[\\]{}".indexOf(c) < 0)) {
            throw new IllegalArgumentException("not a header name: " + name);
        }
        if (value.chars().anyMatch(c -> c < 0x20 && c != '\t' || c >= 0x7f && c <= 0x9f || c > 0xff)) {
            throw new IllegalArgumentException("a header value is one line of Latin-1: " + name);
        }
        return value;
    }

    private static JsonCodec json77() {
        Json77 json = Json77.builder().build();
        return new JsonCodec() {
            @Override public byte[] write(Object value) { return json.writeBytes(value); }

            @Override public Object read(byte[] bytes, java.lang.reflect.Type type) {
                return json.bind(json.parse(new String(bytes, StandardCharsets.UTF_8)), type);
            }
        };
    }
}
