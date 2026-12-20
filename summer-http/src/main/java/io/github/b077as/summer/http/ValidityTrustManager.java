package io.github.b077as.summer.http;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * Wraps the JDK trust manager and always checks the validity dates of every certificate the client presents. The JDK accepts a certificate that is
 * itself pinned in the trust store (a self-signed client certificate trusted directly, a common mTLS setup) WITHOUT looking at its dates, so an
 * expired or not-yet-valid pinned certificate would still log in. Found by TlsTest.expiredAndNotYetValidClientCertificates...
 */
final class ValidityTrustManager extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager delegate;

    ValidityTrustManager(X509ExtendedTrustManager delegate) { this.delegate = delegate; }

    private static void dates(X509Certificate[] chain) throws CertificateException {
        for (X509Certificate c : chain) c.checkValidity();                // CertificateExpiredException / CertificateNotYetValidException
    }

    @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException { delegate.checkClientTrusted(chain, authType, socket); dates(chain); }
    @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException { delegate.checkClientTrusted(chain, authType, engine); dates(chain); }
    @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException { delegate.checkClientTrusted(chain, authType); dates(chain); }
    @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException { delegate.checkServerTrusted(chain, authType, socket); }
    @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException { delegate.checkServerTrusted(chain, authType, engine); }
    @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException { delegate.checkServerTrusted(chain, authType); }
    @Override public X509Certificate[] getAcceptedIssuers() { return delegate.getAcceptedIssuers(); }
}
