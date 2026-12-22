package io.github.b077as.summer.mail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** DKIM (RFC 6376, and Ed25519 of RFC 8463), relaxed/relaxed: the receiver can tell the message is the domain's. */
final class Dkim {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._\\-]{1,200}");
    private static final List<String> SIGNED = List.of("from", "to", "cc", "subject", "date", "message-id", "reply-to", "in-reply-to",
            "references", "mime-version", "content-type", "content-transfer-encoding", "list-unsubscribe", "list-unsubscribe-post");

    private final String domain;
    private final String selector;
    private final PrivateKey key;
    private final boolean rsa;

    Dkim(String domain, String selector, Path pem) {
        if (!NAME.matcher(domain).matches() || !NAME.matcher(selector).matches()) {
            throw new IllegalArgumentException("mail.dkim.domain and mail.dkim.selector are DNS names");
        }
        this.domain = domain;
        this.selector = selector;
        String text;
        try {
            text = Files.readString(pem);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read mail.dkim.key", e);
        }
        if (!text.contains("-----BEGIN PRIVATE KEY-----")) {
            throw new IllegalArgumentException("mail.dkim.key is a PKCS#8 PEM key (BEGIN PRIVATE KEY): openssl pkcs8 -topk8 -nocrypt");
        }
        byte[] der = Base64.getMimeDecoder().decode(text.replaceAll("-----[^-]+-----", ""));
        PrivateKey read;
        boolean isRsa = true;
        try {
            read = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (GeneralSecurityException notRsa) {
            try {
                read = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(der));
                isRsa = false;
            } catch (GeneralSecurityException e) {
                throw new IllegalArgumentException("mail.dkim.key is neither an RSA nor an Ed25519 key", e);
            }
        }
        if (read instanceof RSAPrivateKey r && r.getModulus().bitLength() < 2048) throw new IllegalArgumentException("a DKIM RSA key has at least 2048 bits");
        this.key = read;
        this.rsa = isRsa;
    }

    /** The {@code DKIM-Signature} header for a message. */
    Mime.Header sign(Mime.Message message, long seconds) {
        try {
            StringBuilder signed = new StringBuilder();
            List<String> names = new ArrayList<>();
            for (String name : SIGNED) {
                for (Mime.Header h : message.headers()) {
                    if (!h.name().equalsIgnoreCase(name)) continue;
                    signed.append(relaxed(h.name(), h.value())).append("\r\n");
                    names.add(name);
                }
            }
            names.add("from");      // signed once more than it is there: a second From added on the way breaks the signature
            String bodyHash = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(relaxedBody(message.body())));
            String value = "v=1; a=" + (rsa ? "rsa-sha256" : "ed25519-sha256") + "; c=relaxed/relaxed; d=" + domain + ";\r\n s=" + selector
                    + "; t=" + seconds + ";\r\n h=" + String.join(":", names) + ";\r\n bh=" + bodyHash + ";\r\n b=";
            signed.append(relaxed("DKIM-Signature", value));
            byte[] data = signed.toString().getBytes(StandardCharsets.UTF_8);
            Signature signer = Signature.getInstance(rsa ? "SHA256withRSA" : "Ed25519");
            signer.initSign(key);
            signer.update(rsa ? data : MessageDigest.getInstance("SHA-256").digest(data));
            String b = Base64.getEncoder().encodeToString(signer.sign());
            StringBuilder folded = new StringBuilder(value);
            for (int i = 0; i < b.length(); i += 72) folded.append("\r\n ").append(b, i, Math.min(b.length(), i + 72));
            return new Mime.Header("DKIM-Signature", folded.toString());
        } catch (GeneralSecurityException e) {
            throw new MailException("DKIM signing failed", e);
        }
    }

    static String relaxed(String name, String value) {
        return name.toLowerCase(Locale.ROOT) + ":" + value.replace("\r\n", "").replaceAll("[ \t]+", " ").strip();
    }

    static byte[] relaxedBody(byte[] body) {
        String text = new String(body, StandardCharsets.ISO_8859_1).replaceAll("[ \t]+(?=\r\n)", "").replaceAll("[ \t]+", " ");
        int end = text.length();
        while (end >= 2 && text.startsWith("\r\n", end - 2)) end -= 2;
        return end == 0 ? new byte[0] : (text.substring(0, end) + "\r\n").getBytes(StandardCharsets.ISO_8859_1);
    }
}
