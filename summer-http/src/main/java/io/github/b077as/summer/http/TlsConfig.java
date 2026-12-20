package io.github.b077as.summer.http;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * TLS settings. Crypto is the JDK's JSSE; nothing here implements a cipher or a handshake.
 *
 * <pre>{@code
 * TlsConfig.builder()
 *     .pem(Path.of("fullchain.pem"), Path.of("privkey.pem"))        // or .keyStore(path, password)
 *     .clientAuth(TlsConfig.ClientAuth.NEED).trustPem(Path.of("clients-ca.pem"))   // mutual TLS
 *     .build();
 * }</pre>
 *
 * Defaults are modern and safe: TLS 1.3 and 1.2, the JDK's current cipher suites, no client certificates asked for, and files re-read
 * every minute so a renewed certificate takes effect without a restart (new connections only; a broken file keeps the old certificate).
 * Several certificates (call {@code pem}/{@code keyStore} more than once) are chosen by the client's SNI name; the first one is the default.
 */
public final class TlsConfig {
    public enum ClientAuth { NONE, WANT, NEED }

    /** One source of key material: a keystore file, or a PEM certificate chain plus a PKCS#8 private key. */
    record KeySource(Path keyStore, char[] keyStorePassword, Path pemCertChain, Path pemKey) { }

    final List<KeySource> keys;
    final Path trustStore;
    final char[] trustStorePassword;
    final Path trustPem;
    final ClientAuth clientAuth;
    final String[] protocols;
    final String[] cipherSuites;          // null = JDK defaults
    final Duration reloadInterval;        // zero = never

    private TlsConfig(Builder b) {
        keys = List.copyOf(b.keys);
        trustStore = b.trustStore; trustStorePassword = b.trustStorePassword; trustPem = b.trustPem;
        clientAuth = b.clientAuth; protocols = b.protocols; cipherSuites = b.cipherSuites; reloadInterval = b.reloadInterval;
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private final List<KeySource> keys = new ArrayList<>();
        private Path trustStore;
        private char[] trustStorePassword;
        private Path trustPem;
        private ClientAuth clientAuth = ClientAuth.NONE;
        private String[] protocols = {"TLSv1.3", "TLSv1.2"};
        private String[] cipherSuites;
        private Duration reloadInterval = Duration.ofMinutes(1);

        private Builder() { }

        /** A PKCS12 or JKS keystore holding one or more private-key entries. */
        public Builder keyStore(Path keyStore, String password) { keys.add(new KeySource(keyStore, password.toCharArray(), null, null)); return this; }

        /** A PEM certificate chain (leaf first) and an unencrypted PKCS#8 private key ({@code -----BEGIN PRIVATE KEY-----}; RSA, EC or Ed25519). */
        public Builder pem(Path certificateChain, Path privateKey) { keys.add(new KeySource(null, null, certificateChain, privateKey)); return this; }

        /** Trust anchors for client certificates, from a keystore. Required for {@code WANT} and {@code NEED}. */
        public Builder trustStore(Path trustStore, String password) { this.trustStore = trustStore; this.trustStorePassword = password.toCharArray(); return this; }

        /** Trust anchors for client certificates, from a PEM file holding one or more CA certificates. */
        public Builder trustPem(Path caCertificates) { this.trustPem = caCertificates; return this; }

        /** NONE: never ask. WANT: ask, accept clients without one. NEED: no valid certificate, no connection. */
        public Builder clientAuth(ClientAuth auth) { this.clientAuth = auth; return this; }

        public Builder protocols(String... protocols) { if (protocols.length == 0) throw new IllegalArgumentException("no protocols"); this.protocols = protocols.clone(); return this; }

        /** Restrict cipher suites (default: the JDK's, which already excludes the broken ones). */
        public Builder cipherSuites(String... suites) { this.cipherSuites = suites.length == 0 ? null : suites.clone(); return this; }

        /** How often key and trust files are checked for changes; {@link Duration#ZERO} turns hot reload off. */
        public Builder reloadInterval(Duration d) { if (d == null || d.isNegative()) throw new IllegalArgumentException("reloadInterval"); this.reloadInterval = d; return this; }

        public TlsConfig build() {
            if (keys.isEmpty()) throw new IllegalArgumentException("TLS needs a certificate: call keyStore(...) or pem(...)");
            if (clientAuth != ClientAuth.NONE && trustStore == null && trustPem == null)
                throw new IllegalArgumentException("clientAuth " + clientAuth + " needs trust anchors: call trustStore(...) or trustPem(...)");
            return new TlsConfig(this);
        }
    }
}
