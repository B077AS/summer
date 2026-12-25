package io.github.b077as.summer.http;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;

/**
 * Builds the {@link SSLContext} from a {@link TlsConfig} and rebuilds it when the files change. The current context is swapped atomically:
 * new connections get the new certificate, connections in flight keep theirs, and a file that fails to load leaves the old context in place.
 */
final class TlsContexts {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");
    private static final char[] INTERNAL = "summer-internal".toCharArray();   // only protects entries inside an in-memory keystore

    private static final byte[] TEST = "summer".getBytes(StandardCharsets.US_ASCII);

    private final TlsConfig cfg;
    private volatile SSLContext current;
    private volatile long[] stamps;

    TlsContexts(TlsConfig cfg) throws IOException {
        this.cfg = cfg;
        long[] st = stamps();
        try { this.current = build(); } catch (GeneralSecurityException e) { throw new IOException("cannot initialize TLS: " + e.getMessage(), e); }
        this.stamps = st;
    }

    SSLContext current() { return current; }
    TlsConfig config() { return cfg; }

    /** @return true if the files changed and the context was replaced */
    boolean reloadIfChanged() {
        long[] now = null;
        try {
            now = stamps();
            if (java.util.Arrays.equals(now, stamps)) return false;
            SSLContext fresh = build();
            current = fresh;
            stamps = now;
            LOG.log(System.Logger.Level.INFO, "TLS certificate files changed: reloaded (new connections use the new certificate)");
            return true;
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "TLS reload failed, keeping the previous certificate: " + e);
            // do not retry the same broken files every tick; what was written since they were read is news, though
            if (now != null) stamps = now;
            return false;
        }
    }

    private long[] stamps() throws IOException {
        List<Path> files = new ArrayList<>();
        for (TlsConfig.KeySource k : cfg.keys) { if (k.keyStore() != null) files.add(k.keyStore()); else { files.add(k.pemCertChain()); files.add(k.pemKey()); } }
        if (cfg.trustStore != null) files.add(cfg.trustStore);
        if (cfg.trustPem != null) files.add(cfg.trustPem);
        long[] out = new long[files.size() * 2];
        for (int i = 0; i < files.size(); i++) {
            out[i * 2] = Files.getLastModifiedTime(files.get(i)).toMillis();
            out[i * 2 + 1] = Files.size(files.get(i));
        }
        return out;
    }

    private SSLContext build() throws IOException, GeneralSecurityException {
        KeyStore all = KeyStore.getInstance("PKCS12");
        all.load(null, null);
        int n = 0;
        List<X509Certificate> leaves = new ArrayList<>();
        for (TlsConfig.KeySource src : cfg.keys) {
            if (src.keyStore() != null) {
                KeyStore ks = loadKeyStore(src.keyStore(), src.keyStorePassword());
                for (Enumeration<String> e = ks.aliases(); e.hasMoreElements(); ) {
                    String alias = e.nextElement();
                    if (!ks.isKeyEntry(alias)) continue;
                    Certificate[] chain = ks.getCertificateChain(alias);
                    all.setKeyEntry(String.format("%03d-%s", n++, alias), ks.getKey(alias, src.keyStorePassword()), INTERNAL, chain);
                    if (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate leaf) leaves.add(leaf);
                }
            } else {
                Certificate[] chain = readCertificates(src.pemCertChain()).toArray(new Certificate[0]);
                if (chain.length == 0) throw new IOException("no certificate in " + src.pemCertChain());
                PrivateKey key = readPrivateKey(src.pemKey(), chain[0]);
                if (!belongTogether(key, chain[0])) throw new IOException(src.pemKey() + " is not the key of the certificate in " + src.pemCertChain());
                all.setKeyEntry(String.format("%03d-pem", n++), key, INTERNAL, chain);
                if (chain[0] instanceof X509Certificate leaf) leaves.add(leaf);
            }
        }
        if (n == 0) throw new IOException("the configured key sources contain no private key");
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(all, INTERNAL);
        KeyManager[] kms = {new SniKeyManager((X509ExtendedKeyManager) kmf.getKeyManagers()[0], leaves)};

        TrustManager[] tms = null;
        if (cfg.clientAuth != TlsConfig.ClientAuth.NONE) {
            KeyStore trust;
            if (cfg.trustStore != null) trust = loadKeyStore(cfg.trustStore, cfg.trustStorePassword);
            else {
                trust = KeyStore.getInstance("PKCS12");
                trust.load(null, null);
                int i = 0;
                for (Certificate c : readCertificates(cfg.trustPem)) trust.setCertificateEntry("ca-" + i++, c);
                if (i == 0) throw new IOException("no CA certificate in " + cfg.trustPem);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            tms = tmf.getTrustManagers();
            for (int i = 0; i < tms.length; i++) if (tms[i] instanceof javax.net.ssl.X509ExtendedTrustManager x) tms[i] = new ValidityTrustManager(x);   // see its javadoc: pinned certificates skip date checks in the JDK
        }
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kms, tms, null);
        return ctx;
    }

    /**
     * Two files are renewed one after the other: a new certificate with the old key would load, and then fail every handshake.
     */
    private static boolean belongTogether(PrivateKey key, Certificate leaf) throws GeneralSecurityException {
        String algorithm = switch (leaf.getPublicKey().getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            case "EdDSA" -> "EdDSA";
            default -> null;
        };
        if (algorithm == null) return true;
        Signature signature = Signature.getInstance(algorithm);
        try {
            signature.initSign(key);
            signature.update(TEST);
            byte[] signed = signature.sign();
            signature.initVerify(leaf.getPublicKey());
            signature.update(TEST);
            return signature.verify(signed);
        } catch (InvalidKeyException | SignatureException e) {         // not even of the same kind or size
            return false;
        }
    }

    private static KeyStore loadKeyStore(Path path, char[] password) throws IOException, GeneralSecurityException {
        IOException first = null;
        for (String type : new String[]{"PKCS12", "JKS"}) {
            try (InputStream in = Files.newInputStream(path)) {
                KeyStore ks = KeyStore.getInstance(type);
                ks.load(in, password);
                return ks;
            } catch (IOException e) { if (first == null) first = e; }
        }
        throw new IOException("cannot read keystore " + path + " (wrong password or format?): " + first.getMessage(), first);
    }

    private static Collection<? extends Certificate> readCertificates(Path pem) throws IOException, GeneralSecurityException {
        try (InputStream in = Files.newInputStream(pem)) { return CertificateFactory.getInstance("X.509").generateCertificates(in); }
    }

    private static PrivateKey readPrivateKey(Path pem, Certificate leaf) throws IOException, GeneralSecurityException {
        String text = Files.readString(pem, StandardCharsets.US_ASCII);
        if (text.contains("BEGIN ENCRYPTED PRIVATE KEY")) throw new IOException(pem + ": encrypted keys are not supported; decrypt with: openssl pkcs8 -in key.pem -out key-plain.pem -nocrypt");
        if (text.contains("BEGIN RSA PRIVATE KEY") || text.contains("BEGIN EC PRIVATE KEY"))
            throw new IOException(pem + ": traditional (PKCS#1/SEC1) key format; convert with: openssl pkcs8 -topk8 -nocrypt -in key.pem -out key-pkcs8.pem");
        int a = text.indexOf("-----BEGIN PRIVATE KEY-----"), b = text.indexOf("-----END PRIVATE KEY-----");
        if (a < 0 || b < 0) throw new IOException(pem + ": no PKCS#8 private key found (expected -----BEGIN PRIVATE KEY-----)");
        byte[] der = Base64.getMimeDecoder().decode(text.substring(a + "-----BEGIN PRIVATE KEY-----".length(), b));
        GeneralSecurityException last = null;
        for (String alg : new String[]{leaf.getPublicKey().getAlgorithm(), "RSA", "EC", "Ed25519"}) {
            try { return KeyFactory.getInstance(alg).generatePrivate(new PKCS8EncodedKeySpec(der)); }
            catch (GeneralSecurityException e) { last = e; }
        }
        throw new IOException(pem + ": unsupported private key type: " + (last == null ? "" : last.getMessage()), last);
    }
}
