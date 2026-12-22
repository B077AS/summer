package io.github.b077as.summer.security;

import io.github.b077as.json.Json77;
import io.github.b077as.json.TypeRef;
import io.github.b077as.summer.web.Unauthorized;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** What checking any signed token shares. Nothing here trusts a token before its signature has been checked. */
final class Jose {
    private static final int MAX_TOKEN = 8192;
    private static final long SKEW = 30;
    private static final Json77 JSON = Json77.builder().build();

    private Jose() { }

    /** The three parts, or a refusal. */
    static String[] parts(String token) {
        if (token.length() > MAX_TOKEN || token.indexOf('=') >= 0) throw invalid();
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3) throw invalid();
        return parts;
    }

    static Map<String, Object> object(String part) {
        try {
            String text = new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
            Map<String, Object> object = JSON.read(text, new TypeRef<Map<String, Object>>() { });
            if (object == null) throw invalid();
            return object;
        } catch (Unauthorized e) {
            throw e;
        } catch (RuntimeException e) {   // not base64, not JSON, the same member twice
            throw invalid();
        }
    }

    /**
     * What the token says it is from, or null when it says nothing readable. Only for choosing who checks it: it is
     * checked again there, after the signature.
     */
    static String claimedIssuer(String token) {
        try {
            return object(parts(token)[1]).get("iss") instanceof String issuer ? issuer : null;
        } catch (Unauthorized e) {
            return null;
        }
    }

    /** Issuer, audience and times of verified claims; returns the subject. */
    static String subject(Map<String, Object> claims, String issuer, String audience, long now) {
        Object to = claims.get("aud");
        if (!issuer.equals(claims.get("iss")) || !(audience.equals(to) || to instanceof List<?> many && many.contains(audience))) {
            throw invalid();
        }
        if (!(claims.get("exp") instanceof Number expires) || expires.longValue() + SKEW <= now) throw invalid();
        if (claims.containsKey("nbf") && !(claims.get("nbf") instanceof Number from && from.longValue() - SKEW <= now)) throw invalid();
        if (!(claims.get("sub") instanceof String subject) || subject.isEmpty()) throw invalid();
        return subject;
    }

    static Signature signature(String algorithm) throws GeneralSecurityException {
        return Signature.getInstance(switch (algorithm) {
            case "RS256" -> "SHA256withRSA";
            case "ES256" -> "SHA256withECDSAinP1363Format";   // JOSE sends r and s bare, not as DER
            case "EdDSA" -> "Ed25519";
            default -> throw new GeneralSecurityException("not an algorithm: " + algorithm);
        });
    }

    static boolean verifies(String algorithm, PublicKey key, String input, String signature) {
        try {
            Signature verifier = signature(algorithm);
            verifier.initVerify(key);
            verifier.update(input.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.getUrlDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    static Unauthorized invalid() { return new Unauthorized("invalid or expired token"); }
}
