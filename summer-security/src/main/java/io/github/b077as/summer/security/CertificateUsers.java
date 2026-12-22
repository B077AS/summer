package io.github.b077as.summer.security;

import java.security.cert.X509Certificate;
import java.util.Optional;

/**
 * Which user a client certificate stands for. The TLS handshake has already checked that a trusted authority signed it and
 * that it is in date; this says who it names, for example by the subject's common name or by a stored fingerprint.
 */
public interface CertificateUsers {
    Optional<? extends User> byCertificate(X509Certificate certificate);
}
