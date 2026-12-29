package io.github.b077as.summer.mail;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.PageRenderer;
import io.github.b077as.summer.core.PreDispose;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * {@code @Use(Mailer.class)}: sends {@link Mail} through an SMTP server.
 *
 * <pre>
 * mail.host=smtp.example.com
 * mail.user=app@example.com
 * mail.password=${SMTP_PASSWORD}
 * mail.from=Example &lt;app@example.com&gt;
 * </pre>
 *
 * The connection is encrypted and the server's certificate checked unless {@code mail.security=none}: STARTTLS on port 587,
 * TLS from the start with {@code mail.port=465}. Without a server, {@code mail.folder=target/mail} writes each message to a
 * file and {@code mail.capture=true} keeps them for a test. Connections are reused.
 */
@Component
public class Mailer {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.mail");
    private static final long IDLE = TimeUnit.SECONDS.toNanos(30);
    private static final int WAITING = 1000;
    private static final int KEPT = 1000;

    private final Optional<PageRenderer> pages;
    private final Smtp.Server server;       // null when nothing is really sent
    private final Address from;
    private final Path folder;
    private final boolean capture;
    private final Dkim dkim;
    private final Semaphore connections;
    private final long wait;
    private final ConcurrentLinkedDeque<Smtp> idle = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<Sent> sent = new ConcurrentLinkedDeque<>();
    private final Semaphore waiting = new Semaphore(WAITING);
    private final ExecutorService background = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("summer-mail-", 0).factory());
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;

    public Mailer(Optional<PageRenderer> pages, Optional<MailToken> token,
                  @Config("mail.host") @Default("") String host, @Config("mail.port") @Default("0") int port,
                  @Config("mail.security") @Default("") String security,
                  @Config("mail.user") @Default("") String user, @Config("mail.password") @Default("") String password,
                  @Config("mail.from") @Default("") String from,
                  @Config("mail.hello") @Default("") String hello, @Config("mail.timeout") @Default("30s") Duration timeout,
                  @Config("mail.connections") @Default("4") int connections,
                  @Config("mail.trust-certificates") @Default("") String trust,
                  @Config("mail.folder") @Default("") String folder, @Config("mail.capture") @Default("false") boolean capture,
                  @Config("mail.dkim.domain") @Default("") String dkimDomain, @Config("mail.dkim.selector") @Default("") String selector,
                  @Config("mail.dkim.key") @Default("") String dkimKey) {
        this.pages = pages;
        this.from = from.isEmpty() ? null : Address.of(from);
        this.folder = folder.isEmpty() ? null : Path.of(folder);
        this.capture = capture;
        if (connections < 1) throw new IllegalArgumentException("mail.connections is at least 1");
        if (timeout.toMillis() < 1 || timeout.toMillis() > Integer.MAX_VALUE) throw new IllegalArgumentException("mail.timeout is a positive time");
        this.connections = new Semaphore(connections, true);
        this.wait = timeout.toNanos();
        if (dkimDomain.isEmpty() != dkimKey.isEmpty() || dkimKey.isEmpty() != selector.isEmpty()) {
            throw new IllegalArgumentException("mail.dkim.domain, mail.dkim.selector and mail.dkim.key go together");
        }
        this.dkim = dkimKey.isEmpty() ? null : new Dkim(dkimDomain, selector, Path.of(dkimKey));
        if (capture || this.folder != null) {
            this.server = null;
            LOG.log(System.Logger.Level.WARNING, "mail is not sent: " + (capture ? "mail.capture=true" : "it is written to " + this.folder));
            return;
        }
        if (host.isBlank()) throw new IllegalStateException("set mail.host, or mail.folder or mail.capture to send nothing");
        Smtp.Security wanted = switch (security.toLowerCase(Locale.ROOT)) {
            case "" -> port == 465 ? Smtp.Security.TLS : Smtp.Security.STARTTLS;
            case "starttls" -> Smtp.Security.STARTTLS;
            case "tls" -> Smtp.Security.TLS;
            case "none" -> Smtp.Security.NONE;
            default -> throw new IllegalArgumentException("mail.security is starttls, tls or none");
        };
        if (!user.isEmpty() && password.isEmpty() && token.isEmpty()) throw new IllegalStateException("mail.user needs mail.password, or a MailToken component");
        if (user.isEmpty() && token.isPresent()) throw new IllegalStateException("a MailToken needs mail.user");
        if (wanted == Smtp.Security.NONE && !user.isEmpty() && !loopback(host)) {
            throw new IllegalStateException("mail.security=none would send the password unencrypted: only a server on this machine may have it");
        }
        int number = port != 0 ? port : wanted == Smtp.Security.TLS ? 465 : wanted == Smtp.Security.STARTTLS ? 587 : 25;
        this.server = new Smtp.Server(host, number, wanted, sockets(trust), user, password, token.orElse(null),
                hello.isEmpty() ? hostName() : hello, timeout);
    }

    /**
     * Sends now and returns the {@code Message-ID}. The calling thread waits for the server, which on a virtual thread costs
     * little.
     *
     * @throws MailException if the server did not take it, for any recipient
     */
    public String send(Mail mail) {
        Composed composed = compose(mail);
        deliver(composed);
        return composed.letter.id();
    }

    /**
     * Returns at once and sends on a thread of its own, trying three more times if the server is away. The message is in
     * memory until it is gone, so a restart loses it: {@link Outbox} does not. To send only if a transaction commits:
     * {@code Transaction.afterCommit(() -> mailer.later(mail))}.
     */
    public String later(Mail mail) {
        Composed composed = compose(mail);
        if (!waiting.tryAcquire()) throw new MailException(WAITING + " messages are waiting already", false);
        boolean submitted = false;
        try {
            background.execute(() -> {
                try {
                    retrying(composed);
                } finally {
                    waiting.release();
                }
            });
            submitted = true;
        } finally {
            if (!submitted) waiting.release();
        }
        return composed.letter.id();
    }

    private void retrying(Composed composed) {
        for (int attempt = 0; ; attempt++) {
            try {
                deliver(composed);
                return;
            } catch (MailException e) {
                if (e.permanent() || attempt == 3) {
                    LOG.log(System.Logger.Level.ERROR, "mail " + composed.letter.id() + " was not sent", e);
                    return;
                }
                try {
                    Thread.sleep(Duration.ofSeconds(new long[] {1, 10, 60}[attempt]));
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    LOG.log(System.Logger.Level.ERROR, "mail " + composed.letter.id() + " was not sent: the application stopped");
                    return;
                }
            }
        }
    }

    /** With {@code mail.capture=true}, what would have gone out, oldest first. */
    public List<Sent> sent() { return List.copyOf(sent); }

    // ------------------------------------------------------------------

    /** A message ready to go, and, for a test, what is in it. */
    record Composed(Letter letter, byte[] bytes, String subject, String text, String html) { }

    Composed compose(Mail mail) {
        Address sender = mail.from != null ? mail.from : from;
        if (sender == null) throw new IllegalStateException("say who it is from: mail.from, or Mail.from(...)");
        if (mail.to.isEmpty() && mail.cc.isEmpty() && mail.bcc.isEmpty()) throw new IllegalStateException("a message needs a recipient");
        if (mail.subject == null) throw new IllegalStateException("a message needs a subject");
        String html = mail.html;
        if (mail.page != null) {
            if (html != null) throw new IllegalStateException("give a message page(...) or html(...), not both");
            html = pages.orElseThrow(() -> new IllegalStateException("page(...) needs @Use(Pages.class)")).html(mail.page, mail.lang);
        }
        String text = mail.text != null ? mail.text : html != null ? Mime.plain(html) : null;
        if (text == null) throw new IllegalStateException("a message needs a text, html or a page");

        List<String> recipients = new ArrayList<>();
        boolean international = sender.international();
        for (List<Address> list : List.of(mail.to, mail.cc, mail.bcc)) {
            for (Address a : list) {
                if (!recipients.contains(a.mailbox())) recipients.add(a.mailbox());
                international |= a.international();
            }
        }
        for (Address a : mail.replyTo) international |= a.international();
        if (recipients.size() > 100) throw new IllegalStateException("at most 100 recipients a message: send several");

        byte[] unique = new byte[16];
        random.nextBytes(unique);
        String id = "<" + HexFormat.of().formatHex(unique) + "@" + sender.domain() + ">";
        ZonedDateTime now = ZonedDateTime.now();
        Mime.Message message = Mime.write(mail, sender, id, now, html, text);
        if (dkim != null) {
            List<Mime.Header> headers = new ArrayList<>(message.headers());
            headers.addFirst(dkim.sign(message, now.toEpochSecond()));
            message = new Mime.Message(headers, message.body());
        }
        byte[] bytes = Mime.join(message);
        Letter letter = new Letter(id, sender.mailbox(), recipients, "", international);
        return new Composed(letter, bytes, mail.subject, text, html);
    }

    /** For {@link Outbox}: the same letter with its bytes inside, to be stored. */
    Letter stored(Mail mail) {
        Composed c = compose(mail);
        return new Letter(c.letter.id(), c.letter.from(), c.letter.recipients(), Base64.getEncoder().encodeToString(c.bytes), c.letter.international());
    }

    void deliver(Letter stored) {
        deliver(new Composed(stored, Base64.getDecoder().decode(stored.message()), "", "", null));
    }

    private void deliver(Composed composed) {
        Letter letter = composed.letter;
        if (server == null) {
            keep(composed);
            return;
        }
        if (closed) throw new MailException("the mailer is closed", false);
        try {
            if (!connections.tryAcquire(wait, TimeUnit.NANOSECONDS)) throw new MailException("every mail connection is busy (mail.connections)", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MailException("interrupted while waiting for a mail connection", e);
        }
        Smtp smtp = null;
        boolean clean = false;
        try {
            smtp = connection();
            smtp.send(letter.from(), letter.recipients(), composed.bytes, letter.international());
            clean = true;
        } catch (IOException e) {
            throw new MailException("the mail server " + server.host() + ":" + server.port() + " could not be used: " + e.getMessage(), e);
        } catch (MailException e) {
            clean = true;       // the server answered; RSET before the next message tells whether the connection still works
            throw e;
        } finally {
            if (smtp != null) {
                if (clean && !closed) {
                    smtp.idleSince = System.nanoTime();
                    idle.addFirst(smtp);
                } else {
                    smtp.close();
                }
            }
            connections.release();
        }
    }

    private Smtp connection() throws IOException {
        for (Smtp smtp = idle.pollFirst(); smtp != null; smtp = idle.pollFirst()) {
            if (System.nanoTime() - smtp.idleSince < IDLE && smtp.reset()) return smtp;
            smtp.close();
        }
        return Smtp.open(server);
    }

    private void keep(Composed composed) {
        Letter letter = composed.letter;
        if (capture) {
            sent.add(new Sent(letter.id(), letter.from(), letter.recipients(), composed.subject, composed.text, composed.html,
                    new String(composed.bytes, StandardCharsets.UTF_8)));
            while (sent.size() > KEPT) sent.pollFirst();
            return;
        }
        try {
            Files.createDirectories(folder);
            Path file = folder.resolve(System.currentTimeMillis() + "-" + letter.id().substring(1, 9) + ".eml");
            Files.write(file, composed.bytes);
            LOG.log(System.Logger.Level.INFO, "mail written to " + file.toAbsolutePath());
        } catch (IOException e) {
            throw new MailException("cannot write to mail.folder", e);
        }
    }

    /** What {@code later} holds gets ten seconds to leave. */
    @PreDispose
    public void stop() {
        background.shutdown();
        try {
            if (!background.awaitTermination(10, TimeUnit.SECONDS)) background.shutdownNow();
        } catch (InterruptedException e) {
            background.shutdownNow();
            Thread.currentThread().interrupt();
        }
        closed = true;
        for (Smtp smtp = idle.pollFirst(); smtp != null; smtp = idle.pollFirst()) smtp.close();
    }

    private static boolean loopback(String host) {
        return host.equalsIgnoreCase("localhost") || host.equals("::1") || host.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}");
    }

    private static String hostName() {
        try {
            String name = InetAddress.getLocalHost().getCanonicalHostName();
            return name.matches("[A-Za-z0-9.\\-]+") && name.contains(".") && !name.matches("[0-9.]+") ? name : "localhost";
        } catch (UnknownHostException e) {
            return "localhost";
        }
    }

    /** The JDK's trusted certificates, or those of a PEM file for a server with its own. */
    private static SSLSocketFactory sockets(String pem) {
        if (pem.isEmpty()) return (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (InputStream in = Files.newInputStream(Path.of(pem))) {
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int i = 0;
            for (Certificate c : CertificateFactory.getInstance("X.509").generateCertificates(in)) store.setCertificateEntry("c" + i++, c);
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            return context.getSocketFactory();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read mail.trust-certificates", e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("mail.trust-certificates is not a PEM certificate file", e);
        }
    }
}
