package io.github.b077as.summer.http;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Generates real certificates with the JDK's keytool (the test suite needs no OpenSSL). PKCS12 passwords are all "changeit". */
final class TestCerts {
    static final String PW = "changeit";
    final Path dir;

    private TestCerts(Path dir) { this.dir = dir; }

    static TestCerts create(Path dir) throws Exception {
        TestCerts c = new TestCerts(dir);
        c.keypair("server", "CN=localhost", "dns:localhost,ip:127.0.0.1");
        c.keypair("other", "CN=other.test", "dns:other.test");
        c.keypair("wild", "CN=wild.test", "dns:*.wild.test");
        c.keypair("alice", "CN=alice,O=Acme", null);
        c.keypair("mallory", "CN=mallory", null);            // a client certificate nobody trusts
        c.dated("expired", "CN=expired", "2020/01/01 00:00:00");   // valid for 30 days from 2020: long expired
        c.dated("future", "CN=future", "+1y");                     // not valid until a year from now
        c.trust("validity-trust", "alice", "expired", "future");   // the server TRUSTS all three: only the validity dates can decide
        c.trust("client-trust", "server", "other", "wild");   // what clients trust: our server certificates
        c.trust("server-trust", "alice");                     // what the server trusts for client certificates: alice only
        c.writePem("alice", "alice-ca.pem");                  // the same trust anchor as a PEM file
        return c;
    }

    Path file(String name) { return dir.resolve(name); }

    void keypair(String alias, String dn, String san) throws Exception {
        List<String> a = new ArrayList<>(List.of("-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", dn, "-validity", "30",
                "-keystore", alias + ".p12", "-storepass", PW, "-storetype", "PKCS12"));
        if (san != null) { a.add("-ext"); a.add("SAN=" + san); }
        keytool(a.toArray(new String[0]));
    }

    /** Like {@link #keypair} with an RSA key. */
    void rsaKeypair(String alias, String dn, String san) throws Exception {
        keytool("-genkeypair", "-alias", alias, "-keyalg", "RSA", "-keysize", "2048", "-dname", dn, "-validity", "30", "-ext", "SAN=" + san,
                "-keystore", alias + ".p12", "-storepass", PW, "-storetype", "PKCS12");
    }

    /** Like {@link #keypair}, for localhost and with a name of another kind too, as Windows domains issue them. */
    void otherNameKeypair(String alias) throws Exception {
        keytool("-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=localhost,O=Domain", "-validity", "30",
                "-ext", "2.5.29.17=301EA011060A2B060104018237140203A0030C016182096C6F63616C686F7374", "-keystore", alias + ".p12", "-storepass", PW,
                "-storetype", "PKCS12");
    }

    /** A client certificate with an explicit start date (keytool syntax: "yyyy/MM/dd HH:mm:ss" or "+1y"). */
    void dated(String alias, String dn, String startDate) throws Exception {
        keytool("-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", dn, "-validity", "30", "-startdate", startDate,
                "-keystore", alias + ".p12", "-storepass", PW, "-storetype", "PKCS12");
    }

    void trust(String store, String... aliases) throws Exception {
        for (String alias : aliases) {
            keytool("-exportcert", "-alias", alias, "-keystore", alias + ".p12", "-storepass", PW, "-file", alias + ".cer");
            keytool("-importcert", "-noprompt", "-alias", alias, "-file", alias + ".cer", "-keystore", store + ".p12", "-storepass", PW, "-storetype", "PKCS12");
        }
    }

    private void keytool(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), "keytool " + String.join(" ", args) + "\n" + out);
    }

    void writePem(String alias, String certFile) throws Exception { writePem(alias, certFile, null); }

    /** Writes the certificate (and, if {@code keyFile} is given, the private key as PKCS#8) of a keystore entry as PEM. */
    void writePem(String alias, String certFile, String keyFile) throws Exception {
        KeyStore ks = load(alias + ".p12");
        Certificate cert = ks.getCertificate(alias);
        Files.writeString(file(certFile), pem("CERTIFICATE", cert.getEncoded()), StandardCharsets.US_ASCII);
        if (keyFile != null) Files.writeString(file(keyFile), pem("PRIVATE KEY", ((PrivateKey) ks.getKey(alias, PW.toCharArray())).getEncoded()), StandardCharsets.US_ASCII);
    }

    private static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der) + "\n-----END " + type + "-----\n";
    }

    KeyStore load(String name) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file(name.endsWith(".p12") ? name : name + ".p12"))) { ks.load(in, PW.toCharArray()); }
        return ks;
    }

    /** A client SSLContext that trusts our server certificates and optionally presents the given client key (keystore name, e.g. "alice"). */
    SSLContext client(String clientKeystore) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load("client-trust"));
        KeyManagerFactory kmf = null;
        if (clientKeystore != null) {
            kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(load(clientKeystore), PW.toCharArray());
        }
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf == null ? null : kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }

    /**
     * A client that presents the given certificate EVEN IF the server's list of accepted issuers does not include it. The JDK client is polite
     * and stays anonymous in that case; an attacker is not, and the server's own trust check is what these tests must exercise.
     */
    SSLContext clientForced(String clientKeystore) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load("client-trust"));
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(clientKeystore), PW.toCharArray());
        javax.net.ssl.X509ExtendedKeyManager real = (javax.net.ssl.X509ExtendedKeyManager) kmf.getKeyManagers()[0];
        String alias = clientKeystore;
        javax.net.ssl.X509ExtendedKeyManager forcing = new javax.net.ssl.X509ExtendedKeyManager() {
            public String chooseClientAlias(String[] keyType, java.security.Principal[] issuers, java.net.Socket socket) { return alias; }
            public String chooseEngineClientAlias(String[] keyType, java.security.Principal[] issuers, javax.net.ssl.SSLEngine engine) { return alias; }
            public String[] getClientAliases(String keyType, java.security.Principal[] issuers) { return new String[]{alias}; }
            public String[] getServerAliases(String keyType, java.security.Principal[] issuers) { return null; }
            public String chooseServerAlias(String keyType, java.security.Principal[] issuers, java.net.Socket socket) { return null; }
            public java.security.cert.X509Certificate[] getCertificateChain(String a) { return real.getCertificateChain(a); }
            public java.security.PrivateKey getPrivateKey(String a) { return real.getPrivateKey(a); }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new javax.net.ssl.KeyManager[]{forcing}, tmf.getTrustManagers(), null);
        return ctx;
    }

    /** A client that accepts any server certificate: for tests about WHICH certificate is served. */
    static SSLContext trustAll() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new javax.net.ssl.TrustManager[]{new javax.net.ssl.X509TrustManager() {
            public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
            public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
            public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
        }}, null);
        return ctx;
    }

    /** Server-side TLS config from one PKCS12 keystore. */
    TlsConfig.Builder serverKeystore(String name) { return TlsConfig.builder().keyStore(file(name + ".p12"), PW); }
}
