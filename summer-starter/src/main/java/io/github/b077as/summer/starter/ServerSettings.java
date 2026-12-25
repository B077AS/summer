package io.github.b077as.summer.starter;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.http.PlaintextPolicy;
import io.github.b077as.summer.http.TlsConfig;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The {@code server.*} properties. Anything absent keeps the engine's (finite, safe) default. */
@Config("server")
public record ServerSettings(
        @Default("true") boolean enabled,
        @Default("8080") int port,
        Optional<String> host,
        Optional<Integer> loops,
        Optional<Integer> backlog,
        Optional<Integer> maxConnections,
        Optional<Integer> maxConnectionsPerAddress,
        Optional<Integer> maxRequestLine,
        Optional<Integer> maxHeaderBytes,
        Optional<Integer> maxHeaderCount,
        Optional<Integer> maxBodyBytes,
        Optional<Long> maxBufferedBytes,
        Optional<Integer> maxPipeline,
        @Default("true") boolean http2,
        Optional<Integer> maxConcurrentStreams,
        Optional<Integer> maxMessageBytes,
        Optional<Integer> maxUnsentBytes,
        Optional<Duration> headerTimeout,
        Optional<Duration> bodyTimeout,
        Optional<Duration> idleTimeout,
        Optional<Duration> writeTimeout,
        Optional<Duration> shutdownGrace,
        List<String> trustedProxies,
        Optional<Tls> tls,
        Map<String, Listen> sites) {

    /** {@code server.sites.<name>.*}: where one further site is reached, by a port of its own or by a host name, or several: {@code blog.example.com,blog.localhost}. */
    public record Listen(Optional<Integer> port, Optional<String> host, Optional<String> domain) { }

    /** {@code server.tls.*}: a keystore, or a PEM certificate chain and private key. */
    public record Tls(
            Optional<Path> keystore,
            Optional<String> keystorePassword,
            Optional<Path> certificate,
            Optional<Path> privateKey,
            Optional<Path> truststore,
            Optional<String> truststorePassword,
            Optional<Path> trustCertificates,
            @Default("none") TlsConfig.ClientAuth clientAuth,
            @Default("redirect") PlaintextPolicy plaintext,
            List<String> protocols,
            List<String> cipherSuites,
            Optional<Duration> reloadInterval) {

        public Tls {
            if (keystore.isPresent() == certificate.isPresent()) {
                throw new IllegalArgumentException("set either server.tls.keystore or server.tls.certificate");
            }
            if (certificate.isPresent() != privateKey.isPresent()) {
                throw new IllegalArgumentException("server.tls.certificate and server.tls.private-key go together");
            }
        }

        TlsConfig toConfig() {
            TlsConfig.Builder b = TlsConfig.builder().clientAuth(clientAuth);
            keystore.ifPresent(k -> b.keyStore(k, keystorePassword.orElse("")));
            certificate.ifPresent(c -> b.pem(c, privateKey.orElseThrow()));
            truststore.ifPresent(t -> b.trustStore(t, truststorePassword.orElse("")));
            trustCertificates.ifPresent(b::trustPem);
            if (!protocols.isEmpty()) b.protocols(protocols.toArray(String[]::new));
            if (!cipherSuites.isEmpty()) b.cipherSuites(cipherSuites.toArray(String[]::new));
            reloadInterval.ifPresent(b::reloadInterval);
            return b.build();
        }
    }
}
