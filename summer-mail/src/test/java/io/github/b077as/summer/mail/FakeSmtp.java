package io.github.b077as.summer.mail;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** Just enough of an SMTP server to see what is sent to it, and to misbehave on demand. */
final class FakeSmtp implements AutoCloseable {
    record Delivery(String from, List<String> to, String message) { }

    final List<Delivery> delivered = new CopyOnWriteArrayList<>();
    final List<String> commands = new CopyOnWriteArrayList<>();
    final AtomicInteger connections = new AtomicInteger();
    volatile boolean offerStartTls = true;
    volatile String refuse = "nobody@";
    /** Answered to DATA's end this many times before mail is taken. */
    final AtomicInteger busy = new AtomicInteger();
    volatile boolean silent;
    /** Says it is ready for the message and then reads nothing of it. */
    volatile boolean deaf;

    private final ServerSocket server;
    private final SSLContext tls;
    final Path certificate;

    FakeSmtp(Path dir) throws Exception {
        Path store = dir.resolve("smtp.p12");
        certificate = dir.resolve("smtp.pem");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        run(keytool, "-genkeypair", "-keyalg", "EC", "-alias", "s", "-dname", "CN=localhost", "-ext", "san=dns:localhost", "-validity", "2",
                "-storetype", "PKCS12", "-storepass", "changeit", "-keystore", store.toString());
        run(keytool, "-exportcert", "-rfc", "-alias", "s", "-storepass", "changeit", "-keystore", store.toString(), "-file", certificate.toString());
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keys, "changeit".toCharArray());
        tls = SSLContext.getInstance("TLS");
        tls.init(factory.getKeyManagers(), null, null);
        server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    connections.incrementAndGet();
                    Thread.ofVirtual().start(() -> serve(socket));
                } catch (IOException closed) {
                    return;
                }
            }
        });
    }

    private static void run(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) throw new IllegalStateException("keytool failed");
    }

    int port() { return server.getLocalPort(); }

    private static void write(Socket s, String line) throws IOException {
        s.getOutputStream().write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != '\n') {
            if (b < 0) throw new IOException("closed");
            if (b != '\r') out.write(b);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private void serve(Socket socket) {
        try (Socket plain = socket) {
            Socket s = plain;
            InputStream in = new BufferedInputStream(s.getInputStream());
            boolean secure = false;
            String from = null;
            List<String> to = new ArrayList<>();
            if (silent) {
                Thread.sleep(60_000);
                return;
            }
            write(s, "220 hello");
            while (true) {
                String command = line(in);
                commands.add(command);
                String upper = command.toUpperCase(java.util.Locale.ROOT);
                if (upper.startsWith("EHLO")) {
                    write(s, "250-localhost");
                    if (!secure && offerStartTls) write(s, "250-STARTTLS");
                    write(s, "250-AUTH PLAIN LOGIN");
                    write(s, "250-SIZE " + (deaf ? 100_000_000 : 1_000_000));
                    write(s, "250 PIPELINING");
                } else if (upper.equals("STARTTLS")) {
                    write(s, "220 go");
                    SSLSocket wrapped = (SSLSocket) tls.getSocketFactory().createSocket(s, "localhost", s.getPort(), true);
                    wrapped.setUseClientMode(false);
                    s = wrapped;
                    in = new BufferedInputStream(s.getInputStream());
                    secure = true;
                } else if (upper.startsWith("AUTH PLAIN ")) {
                    String given = new String(Base64.getDecoder().decode(command.substring(11)), StandardCharsets.UTF_8);
                    write(s, secure && given.equals("\0app\0secret") ? "235 ok" : "535 no");
                } else if (upper.startsWith("AUTH XOAUTH2 ")) {
                    String given = new String(Base64.getDecoder().decode(command.substring(13)), StandardCharsets.UTF_8);
                    write(s, secure && given.equals("user=app\u0001auth=Bearer fresh\u0001\u0001") ? "235 ok" : "535 no");
                } else if (upper.startsWith("MAIL FROM:")) {
                    from = command.substring(command.indexOf('<') + 1, command.indexOf('>'));
                    to.clear();
                    write(s, "250 ok");
                } else if (upper.startsWith("RCPT TO:")) {
                    String address = command.substring(command.indexOf('<') + 1, command.indexOf('>'));
                    if (address.startsWith(refuse)) write(s, "550 no such user " + address);
                    else {
                        to.add(address);
                        write(s, "250 ok");
                    }
                } else if (upper.equals("DATA")) {
                    if (to.isEmpty()) {
                        write(s, "554 no recipients");
                        continue;
                    }
                    write(s, "354 go");
                    if (deaf) {
                        Thread.sleep(60_000);
                        return;
                    }
                    StringBuilder message = new StringBuilder();
                    for (String l = line(in); !l.equals("."); l = line(in)) message.append(l.startsWith(".") ? l.substring(1) : l).append("\r\n");
                    if (busy.getAndDecrement() > 0) write(s, "451 busy");
                    else {
                        delivered.add(new Delivery(from, List.copyOf(to), message.toString()));
                        write(s, "250 queued");
                    }
                } else if (upper.equals("RSET")) {
                    write(s, "250 ok");
                } else if (upper.equals("QUIT")) {
                    write(s, "221 bye");
                    return;
                } else {
                    write(s, "502 what");
                }
            }
        } catch (IOException gone) {
            // the client left
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
    }

    @Override public void close() throws IOException { server.close(); }
}
