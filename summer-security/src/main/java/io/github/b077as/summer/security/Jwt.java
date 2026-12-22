package io.github.b077as.summer.security;

import io.github.b077as.json.Json77;
import io.github.b077as.json.TypeRef;
import io.github.b077as.summer.web.Unauthorized;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Signed access tokens (RFC 7519, typed {@code at+jwt} as RFC 9068). The algorithm and the key come from configuration.
 * The token only has to agree: what it says about them is never used to choose.
 */
final class Jwt {
    private static final int MAX_TOKEN = 8192;
    private static final long SKEW = 30;
    private static final String TYPE = "at+jwt";

    private final Json77 json = Json77.builder().build();
    private final String algorithm;
    private final String issuer;
    private final String audience;
    private final SecretKeySpec secret;
    private final PrivateKey signing;
    private final PublicKey verifying;

    Jwt(String algorithm, String secret, String privateKeyFile, String publicKeyFile, String issuer, String audience) {
        this.algorithm = algorithm;
        this.issuer = issuer;
        this.audience = audience.isEmpty() ? issuer : audience;
        if (algorithm.equals("HS256")) {
            byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
            if (bytes.length == 0) {
                bytes = new byte[32];
                new SecureRandom().nextBytes(bytes);
                System.getLogger("io.github.b077as.summer.security").log(System.Logger.Level.WARNING,
                        "security: no security.jwt.secret, so a random one: access tokens end with this process and no other instance accepts them");
            } else if (bytes.length < 32) {
                throw new IllegalArgumentException("security.jwt.secret needs at least 32 bytes of random text");
            }
            this.secret = new SecretKeySpec(bytes, "HmacSHA256");
            this.signing = null;
            this.verifying = null;
            return;
        }
        String family = switch (algorithm) {
            case "RS256" -> "RSA";
            case "ES256" -> "EC";
            case "EdDSA" -> "Ed25519";
            default -> throw new IllegalArgumentException("security.jwt.algorithm is HS256, RS256, ES256 or EdDSA: " + algorithm);
        };
        if (publicKeyFile.isEmpty()) throw new IllegalArgumentException("security.jwt.algorithm=" + algorithm + " needs security.jwt.public-key");
        this.secret = null;
        try {
            KeyFactory keys = KeyFactory.getInstance(family);
            this.verifying = keys.generatePublic(new X509EncodedKeySpec(pem(publicKeyFile, "PUBLIC KEY")));
            this.signing = privateKeyFile.isEmpty() ? null : keys.generatePrivate(new PKCS8EncodedKeySpec(pem(privateKeyFile, "PRIVATE KEY")));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("not a " + algorithm + " key: " + e.getMessage(), e);
        }
        if (verifying instanceof RSAPublicKey rsa && rsa.getModulus().bitLength() < 2048) {
            throw new IllegalArgumentException("an RSA key has at least 2048 bits");
        }
        if (verifying instanceof ECPublicKey ec && ec.getParams().getOrder().bitLength() != 256) {
            throw new IllegalArgumentException("ES256 uses the P-256 curve");
        }
    }

    private static byte[] pem(String file, String label) {
        try {
            String text = Files.readString(Path.of(file));
            if (!text.contains("-----BEGIN " + label + "-----")) throw new IllegalArgumentException(file + " is not a PEM " + label);
            return Base64.getMimeDecoder().decode(text.replaceAll("-----[A-Z ]+-----", ""));
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot read " + file, e);
        }
    }

    String sign(String subject, String id, long now, long expires) {
        if (secret == null && signing == null) throw new IllegalStateException("this application only checks tokens: it has no private key");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("aud", audience);
        claims.put("sub", subject);
        claims.put("iat", now);
        claims.put("exp", expires);
        claims.put("jti", id);
        String input = encode(json.write(Map.of("alg", algorithm, "typ", TYPE))) + "." + encode(json.write(claims));
        return input + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(signature(input));
    }

    private static String encode(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    /** The subject of a token that is ours, unchanged and in time. */
    String subject(String token, long now) {
        if (token.length() > MAX_TOKEN || token.indexOf('=') >= 0) throw invalid();
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) throw invalid();
        try {
            Map<String, Object> header = object(parts[0]);
            if (!algorithm.equals(header.get("alg")) || !TYPE.equals(header.get("typ")) || header.containsKey("crit")) throw invalid();
            if (!verifies(parts[0] + "." + parts[1], Base64.getUrlDecoder().decode(parts[2]))) throw invalid();
            Map<String, Object> claims = object(parts[1]);
            Object to = claims.get("aud");
            if (!issuer.equals(claims.get("iss")) || !(audience.equals(to) || to instanceof List<?> many && many.contains(audience))) {
                throw invalid();
            }
            if (!(claims.get("exp") instanceof Number expires) || expires.longValue() + SKEW <= now) throw invalid();
            if (claims.containsKey("nbf") && !(claims.get("nbf") instanceof Number from && from.longValue() - SKEW <= now)) throw invalid();
            if (!(claims.get("sub") instanceof String subject) || subject.isEmpty()) throw invalid();
            return subject;
        } catch (Unauthorized e) {
            throw e;
        } catch (RuntimeException e) {   // not base64, not JSON, the same member twice
            throw invalid();
        }
    }

    private Map<String, Object> object(String part) {
        String text = new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
        Map<String, Object> object = json.read(text, new TypeRef<Map<String, Object>>() { });
        if (object == null) throw invalid();
        return object;
    }

    private static Unauthorized invalid() { return new Unauthorized("invalid or expired token"); }

    private byte[] signature(String input) {
        try {
            byte[] bytes = input.getBytes(StandardCharsets.US_ASCII);
            if (secret != null) {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(secret);
                return mac.doFinal(bytes);
            }
            Signature signer = signer();
            signer.initSign(signing);
            signer.update(bytes);
            return signer.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean verifies(String input, byte[] given) {
        if (secret != null) return MessageDigest.isEqual(signature(input), given);
        try {
            Signature verifier = signer();
            verifier.initVerify(verifying);
            verifier.update(input.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(given);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private Signature signer() throws GeneralSecurityException {
        return Signature.getInstance(switch (algorithm) {
            case "RS256" -> "SHA256withRSA";
            case "ES256" -> "SHA256withECDSAinP1363Format";   // JOSE sends r and s bare, not as DER
            default -> "Ed25519";
        });
    }
}
