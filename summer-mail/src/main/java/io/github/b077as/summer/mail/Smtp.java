package io.github.b077as.summer.mail;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One connection to a mail server (RFC 5321). Used by one thread at a time. Nothing that goes into a command can hold a line
 * break: addresses were read by {@link Address}.
 */
final class Smtp implements AutoCloseable {
    private static final int MAX_LINE = 4096;
    private static final int MAX_LINES = 100;

    enum Security { STARTTLS, TLS, NONE }

    record Server(String host, int port, Security security, SSLSocketFactory tls, String user, String password, MailToken token,
                  String hello, Duration timeout) { }

    record Reply(int code, List<String> lines) {
        String text() { return code + " " + String.join(" / ", lines); }
    }

    private final Server server;
    /** The connection under the TLS one: closing that one waits for a thread that is writing to it, closing this never does. */
    private volatile Socket tcp;
    private Socket socket;
    private InputStream in;
    private OutputStream out;
    private final Map<String, String> extensions = new HashMap<>();
    /** When this connection was last given back. */
    long idleSince;

    private Smtp(Server server) { this.server = server; }

    static Smtp open(Server server) throws IOException {
        Smtp smtp = new Smtp(server);
        boolean ready = false;
        try {
            smtp.within(() -> {
                smtp.connect();
                return null;
            });
            ready = true;
            return smtp;
        } finally {
            if (!ready) smtp.drop();
        }
    }

    private void connect() throws IOException {
        socket = tcp = new Socket();
        socket.connect(new InetSocketAddress(server.host, server.port), (int) server.timeout.toMillis());
        socket.setSoTimeout((int) server.timeout.toMillis());
        socket.setTcpNoDelay(true);
        if (server.security == Security.TLS) secure();
        else streams();
        expect(read(), 220, "the server's greeting");
        hello();
        if (server.security == Security.STARTTLS) {
            // never carried on without it: somebody in between could simply leave the offer out
            if (!extensions.containsKey("STARTTLS")) throw new MailException("the server offers no STARTTLS; set mail.security=tls, or none for a trusted local relay", true);
            expect(command("STARTTLS"), 220, "STARTTLS");
            // whatever came with the answer was sent unencrypted and must not be read as if it were not
            if (in.available() > 0) throw new MailException("the server sent data before TLS started", false);
            secure();
            hello();
        }
        if (!server.user.isEmpty()) login();
    }

    private void secure() throws IOException {
        SSLSocket tls = (SSLSocket) server.tls.createSocket(socket, server.host, server.port, true);
        SSLParameters parameters = tls.getSSLParameters();
        parameters.setEndpointIdentificationAlgorithm("HTTPS");     // the certificate has to be this host's
        parameters.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
        tls.setSSLParameters(parameters);
        socket = tls;
        tls.startHandshake();
        streams();
    }

    private void streams() throws IOException {
        in = new BufferedInputStream(socket.getInputStream());
        out = socket.getOutputStream();
    }

    private void hello() throws IOException {
        Reply reply = command("EHLO " + server.hello);
        expect(reply, 250, "EHLO");
        extensions.clear();
        for (String line : reply.lines.subList(1, reply.lines.size())) {
            String[] parts = line.strip().split(" ", 2);
            extensions.put(parts[0].toUpperCase(Locale.ROOT), parts.length > 1 ? parts[1].toUpperCase(Locale.ROOT) : "");
        }
    }

    private void login() throws IOException {
        List<String> offered = Arrays.asList(extensions.getOrDefault("AUTH", "").split(" "));
        Base64.Encoder base64 = Base64.getEncoder();
        Reply reply;
        if (server.token != null) {
            String token = "user=" + server.user + "\u0001auth=Bearer " + fresh() + "\u0001\u0001";
            reply = command("AUTH XOAUTH2 " + base64.encodeToString(token.getBytes(StandardCharsets.UTF_8)));
            if (reply.code == 334) reply = command("");     // the server's description of what was wrong
        } else if (offered.contains("PLAIN") || !offered.contains("LOGIN")) {
            reply = command("AUTH PLAIN " + base64.encodeToString(("\0" + server.user + "\0" + server.password).getBytes(StandardCharsets.UTF_8)));
        } else {
            reply = command("AUTH LOGIN");
            if (reply.code == 334) reply = command(base64.encodeToString(server.user.getBytes(StandardCharsets.UTF_8)));
            if (reply.code == 334) reply = command(base64.encodeToString(server.password.getBytes(StandardCharsets.UTF_8)));
        }
        expect(reply, 235, "logging in");
    }

    private String fresh() throws IOException {
        try {
            return server.token.token();
        } catch (Exception e) {
            throw new IOException("MailToken gave no token", e);
        }
    }

    /** Whether an idle connection still works, and is clean for the next message. */
    boolean reset() {
        try {
            return within(() -> command("RSET").code == 250);
        } catch (IOException | MailException e) {
            return false;
        }
    }

    /** Hands over one message, to every recipient or to none. */
    void send(String from, List<String> recipients, byte[] message, boolean international) throws IOException {
        within(() -> {
            transaction(from, recipients, message, international);
            return null;
        });
    }

    private void transaction(String from, List<String> recipients, byte[] message, boolean international) throws IOException {
        if (international && !extensions.containsKey("SMTPUTF8")) throw new MailException("the server takes ASCII addresses only", true);
        String size = extensions.get("SIZE");
        if (size != null && size.strip().matches("[1-9][0-9]{0,17}") && message.length > Long.parseLong(size.strip())) {
            throw new MailException("the message has " + message.length + " bytes and the server takes " + size.strip(), true);
        }
        List<String> commands = new ArrayList<>();
        commands.add("MAIL FROM:<" + from + ">" + (size == null ? "" : " SIZE=" + message.length) + (international ? " SMTPUTF8" : ""));
        for (String to : recipients) commands.add("RCPT TO:<" + to + ">");
        commands.add("DATA");
        boolean pipelined = extensions.containsKey("PIPELINING");
        if (pipelined) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (String c : commands) all.writeBytes((c + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(all.toByteArray());
            out.flush();
        }
        Reply refused = null;
        int rejected = 0;
        for (int i = 0; i < commands.size() - 1; i++) {
            Reply reply = pipelined ? read() : command(commands.get(i));
            if (reply.code / 100 == 2) continue;
            if (refused == null) refused = reply;
            if (i > 0) rejected++;
            if (!pipelined) break;
        }
        if (refused != null && !pipelined) throw failure(refused, "the message was refused");
        Reply data = pipelined ? read() : command("DATA");
        if (refused != null) {
            // the server may still wait for the message; closing without its final dot delivers nothing
            if (data.code == 354) drop();
            throw failure(refused, rejected > 0 ? "a recipient was refused, so nothing was sent" : "the message was refused");
        }
        expect(data, 354, "DATA");
        out.write(stuffed(message));
        out.flush();
        Reply done;
        try {
            done = read();
        } catch (IOException e) {
            throw new MailException("the connection broke after the message was handed over: it may or may not be sent", e);
        }
        expect(done, 250, "the message");
    }

    /** A line that starts with a dot gets a second one, and a dot alone ends the message. */
    static byte[] stuffed(byte[] message) {
        ByteArrayOutputStream result = new ByteArrayOutputStream(message.length + 64);
        boolean start = true;
        for (byte b : message) {
            if (start && b == '.') result.write('.');
            result.write(b);
            start = b == '\n';
        }
        if (!start) result.writeBytes(new byte[] {'\r', '\n'});
        result.writeBytes(new byte[] {'.', '\r', '\n'});
        return result.toByteArray();
    }

    private interface Step<T> {
        T run() throws IOException;
    }

    /**
     * A deadline over the whole exchange: a read timeout alone would not stop a server that answers a byte at a time, and
     * nothing else stops a write that is never read.
     */
    private <T> T within(Step<T> step) throws IOException {
        AtomicBoolean late = new AtomicBoolean();
        Thread watch = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(server.timeout);
                late.set(true);
                drop();
            } catch (InterruptedException done) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            return step.run();
        } catch (IOException | RuntimeException e) {
            // by itself it only says that the socket is closed
            if (late.get()) e.addSuppressed(new IOException("not done within mail.timeout, " + server.timeout.toMillis() + " ms"));
            throw e;
        } finally {
            watch.interrupt();
        }
    }

    private Reply command(String line) throws IOException {
        out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
        return read();
    }

    private Reply read() throws IOException {
        List<String> lines = new ArrayList<>(1);
        while (lines.size() < MAX_LINES) {
            StringBuilder line = new StringBuilder();
            int b;
            while ((b = in.read()) != '\n') {
                if (b < 0) throw new IOException("the server closed the connection");
                if (line.length() >= MAX_LINE) throw new IOException("the server's answer is too long");
                if (b != '\r') line.append((char) b);
            }
            if (line.length() < 3 || !line.substring(0, 3).matches("[2-5][0-9][0-9]")) throw new IOException("that is not an SMTP server's answer");
            lines.add(line.length() > 4 ? line.substring(4).replaceAll("\\p{Cntrl}", "?") : "");
            if (line.length() == 3 || line.charAt(3) != '-') return new Reply(Integer.parseInt(line.substring(0, 3)), lines);
        }
        throw new IOException("the server's answer has too many lines");
    }

    private static void expect(Reply reply, int code, String what) {
        if (reply.code != code) throw failure(reply, what + " failed");
    }

    private static MailException failure(Reply reply, String what) {
        // a server may repeat the address it refuses, and this ends up in logs
        String answer = reply.text().replaceAll("[^\\s<>\"']+@[^\\s<>\"']+", "<address>");
        return new MailException(what + ": " + answer, reply.code >= 500);
    }

    private void drop() {
        try {
            if (tcp != null) tcp.close();
        } catch (IOException ignored) {
            // it is being thrown away
        }
    }

    @Override public void close() {
        try {
            if (tcp != null && !tcp.isClosed()) {
                within(() -> {
                    command("QUIT");
                    socket.close();
                    return null;
                });
            }
        } catch (IOException ignored) {
            // the server has gone first
        } finally {
            drop();
        }
    }
}
