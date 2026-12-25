package io.github.b077as.summer.http;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.X509ExtendedKeyManager;
import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Picks the server certificate by the SNI name the client asked for (subject alternative names, wildcard on one label); falls back to the default (first) entry. */
final class SniKeyManager extends X509ExtendedKeyManager {
    private final X509ExtendedKeyManager delegate;
    private final List<X509Certificate> all;                        // with every kind of key, in configuration order: the first is the default

    SniKeyManager(X509ExtendedKeyManager delegate, List<X509Certificate> certificates) { this.delegate = delegate; this.all = certificates; }

    @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
        String host = null;
        if (socket instanceof SSLSocket s && s.getHandshakeSession() instanceof ExtendedSSLSession es) host = hostOf(es.getRequestedServerNames());
        return choose(keyType, issuers, host);
    }

    @Override public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
        String host = null;
        if (engine != null && engine.getHandshakeSession() instanceof ExtendedSSLSession es) host = hostOf(es.getRequestedServerNames());
        return choose(keyType, issuers, host);
    }

    /**
     * The JDK asks for one kind of key after another and takes the first answer. So when the right certificate has another
     * kind of key the answer is null, not the best one of this kind.
     */
    private String choose(String keyType, Principal[] issuers, String host) {
        String[] aliases = delegate.getServerAliases(keyType, issuers);
        if (aliases == null || aliases.length == 0) return null;
        Arrays.sort(aliases);                                        // aliases are numbered in configuration order too
        if (host != null) {
            for (String a : aliases) if (matches(leaf(a), host)) return a;
            for (X509Certificate c : all) if (matches(c, host)) return null;
        }
        for (String a : aliases) if (leaf(a).equals(all.get(0))) return a;     // the default
        Set<List<?>> names = names(all.get(0));                      // or the same site's certificate with this kind of key
        for (String a : aliases) if (names(leaf(a)).equals(names)) return a;
        return null;
    }

    private X509Certificate leaf(String alias) { return delegate.getCertificateChain(alias)[0]; }

    private static Set<List<?>> names(X509Certificate leaf) {
        try {
            Collection<List<?>> sans = leaf.getSubjectAlternativeNames();
            if (sans != null) return new HashSet<>(sans);
        } catch (CertificateParsingException ignored) { }
        return Set.of(List.of(leaf.getSubjectX500Principal()));
    }

    private static String hostOf(List<SNIServerName> names) {
        for (SNIServerName n : names) if (n instanceof SNIHostName h) return h.getAsciiName().toLowerCase(Locale.ROOT);
        return null;
    }

    static boolean matches(X509Certificate cert, String host) {
        boolean sawDns = false;
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> san : sans) {
                    if (((Integer) san.get(0)) == 2) {               // dNSName
                        sawDns = true;
                        if (nameMatches(((String) san.get(1)).toLowerCase(Locale.ROOT), host)) return true;
                    }
                }
            }
        } catch (CertificateParsingException ignored) { }
        if (sawDns) return false;                                    // RFC 6125: SANs present, CN is not consulted
        String subject = cert.getSubjectX500Principal().getName(javax.security.auth.x500.X500Principal.RFC2253);
        for (String part : subject.split("(?<!\\\\),")) if (part.startsWith("CN=") && nameMatches(part.substring(3).toLowerCase(Locale.ROOT), host)) return true;
        return false;
    }

    private static boolean nameMatches(String pattern, String host) {
        if (pattern.equals(host)) return true;
        if (pattern.startsWith("*.")) {
            int dot = host.indexOf('.');
            return dot > 0 && host.substring(dot + 1).equals(pattern.substring(2));     // the wildcard covers exactly one label
        }
        return false;
    }

    @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return delegate.getServerAliases(keyType, issuers); }
    @Override public String[] getClientAliases(String keyType, Principal[] issuers) { return delegate.getClientAliases(keyType, issuers); }
    @Override public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) { return delegate.chooseClientAlias(keyType, issuers, socket); }
    @Override public X509Certificate[] getCertificateChain(String alias) { return delegate.getCertificateChain(alias); }
    @Override public PrivateKey getPrivateKey(String alias) { return delegate.getPrivateKey(alias); }
}
