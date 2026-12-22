package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.TlsInfo;
import io.github.b077as.summer.web.Filter;

import java.util.List;
import java.util.Optional;

/**
 * {@code @Use(CertificateAuth.class)}: mutual TLS. The server must ask for client certificates, and TLS must end here, not at
 * a proxy.
 */
@Component
@Order(-950)
@Use(Security.class)
public class CertificateAuth implements Authenticator, Filter {
    private final CertificateUsers users;
    private final List<String> trustedOrigins;

    public CertificateAuth(CertificateUsers users, @Config("security.trusted-origins") @Default("") List<String> trustedOrigins) {
        this.users = users;
        this.trustedOrigins = List.copyOf(trustedOrigins);
    }

    @Override public Optional<? extends User> authenticate(Request request) {
        TlsInfo tls = request.tls();
        return tls == null || !tls.isClientAuthenticated() ? Optional.empty() : users.byCertificate(tls.clientCertificate());
    }

    @Override public void filter(Exchange exchange, Next next) throws Exception {
        TlsInfo tls = exchange.request().tls();
        if (tls != null && tls.isClientAuthenticated()) Web.refuseOtherSites(exchange.request(), trustedOrigins);
        next.proceed();
    }
}
