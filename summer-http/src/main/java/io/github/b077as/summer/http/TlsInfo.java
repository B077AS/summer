package io.github.b077as.summer.http;

import javax.security.auth.x500.X500Principal;
import java.security.cert.X509Certificate;
import java.util.List;

/**
 * What the TLS handshake established for a request: protocol, cipher, negotiated application protocol, the SNI name the client asked
 * for and, with mutual TLS, the verified client certificate chain. The principal an application sees for an mTLS client comes from here.
 */
public record TlsInfo(String protocol, String cipherSuite, String applicationProtocol, String serverName, List<X509Certificate> clientCertificates) {
    public TlsInfo {
        clientCertificates = List.copyOf(clientCertificates);
    }

    /** True when the client presented a certificate that the server's trust store accepted. */
    public boolean isClientAuthenticated() { return !clientCertificates.isEmpty(); }

    /** The client's own (leaf) certificate, or null. */
    public X509Certificate clientCertificate() { return clientCertificates.isEmpty() ? null : clientCertificates.get(0); }

    /** The leaf certificate's subject in RFC 2253 form, e.g. {@code CN=alice,O=Acme}, or null. */
    public String clientSubject() {
        X509Certificate c = clientCertificate();
        return c == null ? null : c.getSubjectX500Principal().getName(X500Principal.RFC2253);
    }

    /** The leaf certificate's common name, or null. */
    public String clientCommonName() {
        String subject = clientSubject();
        if (subject == null) return null;
        for (String part : subject.split("(?<!\\\\),")) if (part.startsWith("CN=")) return part.substring(3);
        return null;
    }
}
