package io.github.b077as.summer.security;

import io.github.b077as.json.Json77;
import io.github.b077as.json.TypeRef;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.NamedParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The issuer's signing keys (a JWK set), fetched when first needed and again every {@code refresh}, or sooner for a key
 * not seen before, but never more often than {@code pause} apart. When the issuer cannot be reached the old keys serve for
 * {@code maxStale}, then nothing does.
 */
final class KeySet {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final int MAX_BYTES = 256 * 1024;
    private static final int MAX_KEYS = 50;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Json77 JSON = Json77.builder().build();

    record Key(String id, String algorithm, PublicKey key) { }

    private record Fetched(List<Key> keys, long at) { }

    private final String issuer;
    private final String configured;
    private final boolean plainHttp;
    private final long refresh;
    private final long pause;
    private final long maxStale;
    private final ReentrantLock lock = new ReentrantLock();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile Fetched current;
    private volatile long tried = Long.MIN_VALUE / 2;

    KeySet(String issuer, String jwks, boolean plainHttp, Duration refresh, Duration pause, Duration maxStale) {
        this.issuer = issuer;
        this.configured = jwks;
        this.plainHttp = plainHttp;
        this.refresh = refresh.toNanos();
        this.pause = pause.toNanos();
        this.maxStale = maxStale.toNanos();
        safe(issuer);
        if (!jwks.isEmpty()) safe(jwks);
    }

    /** The keys that could have signed a token with this id (null for none) and algorithm. */
    List<Key> find(String id, String algorithm) {
        Fetched now = current;
        long time = System.nanoTime();
        if (now == null || time - now.at >= refresh) now = fetch(now, now == null);
        List<Key> found = matching(now, id, algorithm);
        if (found.isEmpty()) {
            now = fetch(now, true);   // perhaps the issuer has a new key
            found = matching(now, id, algorithm);
        }
        if (now == null || System.nanoTime() - now.at >= refresh + maxStale) {
            throw new HttpError(Status.SERVICE_UNAVAILABLE, "tokens cannot be checked right now");
        }
        return found;
    }

    private static List<Key> matching(Fetched fetched, String id, String algorithm) {
        if (fetched == null) return List.of();
        List<Key> found = fetched.keys.stream()
                .filter(k -> k.algorithm.equals(algorithm) && (id == null || id.equals(k.id))).toList();
        return id == null && found.size() > 1 ? List.of() : found;   // no id and several keys: do not try them all
    }

    /** One caller fetches. Others go on with what there is, unless they have nothing that fits. */
    private Fetched fetch(Fetched seen, boolean wait) {
        if (wait) lock.lock();
        else if (!lock.tryLock()) return seen;
        try {
            if (current != seen) return current;
            long time = System.nanoTime();
            if (time - tried < pause) return current;
            tried = time;
            try {
                current = new Fetched(parse(get(address())), System.nanoTime());
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "security: could not read the keys of " + issuer + ": " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return current;
        } finally {
            lock.unlock();
        }
    }

    /** As configured, or as the issuer's discovery document says. */
    private String address() throws IOException, InterruptedException {
        if (!configured.isEmpty()) return configured;
        String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        Map<String, Object> found = object(get(base + "/.well-known/openid-configuration"));
        if (!issuer.equals(found.get("issuer")) || !(found.get("jwks_uri") instanceof String uri)) {
            throw new IOException("the discovery document is not this issuer's");
        }
        safe(uri);
        return uri;
    }

    private void safe(String address) {
        URI uri = URI.create(address);
        String host = uri.getHost();
        boolean local = host != null && (host.equals("localhost") || host.startsWith("127.") || host.equals("[::1]"));
        if (host == null || uri.getUserInfo() != null
                || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()) && (local || plainHttp))) {
            throw new IllegalArgumentException("an issuer and its keys are read over https: " + address);
        }
    }

    private String get(String address) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(address)).timeout(TIMEOUT).header("Accept", "application/json").build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) throw new IOException(address + " answered " + response.statusCode());
            byte[] bytes = body.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException(address + " sent more than " + MAX_BYTES + " bytes");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static Map<String, Object> object(String json) {
        return JSON.read(json, new TypeRef<Map<String, Object>>() { });
    }

    /** A key that is not a public signing key of a kind and strength we accept is left out. */
    private static List<Key> parse(String json) throws IOException {
        if (!(object(json).get("keys") instanceof List<?> listed)) throw new IOException("not a key set");
        List<Key> keys = new ArrayList<>();
        for (Object item : listed) {
            if (keys.size() == MAX_KEYS || !(item instanceof Map<?, ?> jwk)) continue;
            if (jwk.containsKey("d") || jwk.containsKey("use") && !"sig".equals(jwk.get("use"))) continue;
            try {
                Key key = key(jwk);
                if (key != null && (!jwk.containsKey("alg") || key.algorithm.equals(jwk.get("alg")))) keys.add(key);
            } catch (GeneralSecurityException | RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "security: skipped a key that could not be read: " + e.getMessage());
            }
        }
        return keys;
    }

    private static Key key(Map<?, ?> jwk) throws GeneralSecurityException {
        String id = jwk.get("kid") instanceof String s ? s : null;
        if ("RSA".equals(jwk.get("kty"))) {
            BigInteger modulus = number(jwk.get("n"));
            BigInteger exponent = number(jwk.get("e"));
            if (modulus.bitLength() < 2048 || modulus.bitLength() > 8192 || exponent.compareTo(BigInteger.valueOf(3)) < 0
                    || exponent.bitLength() > 32 || !exponent.testBit(0)) {
                return null;
            }
            return new Key(id, "RS256", KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent)));
        }
        if ("EC".equals(jwk.get("kty")) && "P-256".equals(jwk.get("crv"))) {
            AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            ECPoint point = new ECPoint(number(jwk.get("x")), number(jwk.get("y")));
            return new Key(id, "ES256", KeyFactory.getInstance("EC")
                    .generatePublic(new ECPublicKeySpec(point, parameters.getParameterSpec(ECParameterSpec.class))));
        }
        if ("OKP".equals(jwk.get("kty")) && "Ed25519".equals(jwk.get("crv")) && jwk.get("x") instanceof String x) {
            byte[] bytes = Base64.getUrlDecoder().decode(x);
            if (bytes.length != 32) return null;
            boolean odd = (bytes[31] & 0x80) != 0;
            bytes[31] &= 0x7f;
            byte[] reversed = new byte[32];   // the point is little-endian, BigInteger is not
            for (int i = 0; i < 32; i++) reversed[i] = bytes[31 - i];
            return new Key(id, "EdDSA", KeyFactory.getInstance("Ed25519")
                    .generatePublic(new EdECPublicKeySpec(NamedParameterSpec.ED25519, new EdECPoint(odd, new BigInteger(1, reversed)))));
        }
        return null;
    }

    private static BigInteger number(Object value) {
        return new BigInteger(1, Base64.getUrlDecoder().decode((String) value));
    }
}
