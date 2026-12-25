package io.github.b077as.summer.mail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MailerTest {
    @TempDir Path dir;

    private static Mailer mailer(int port, String security, String user, String password, String trust, Duration timeout) {
        return new Mailer(Optional.empty(), Optional.empty(), "localhost", port, security, user, password, "Summer <app@example.com>", "test.example",
                timeout, 2, trust, "", false, "", "", "");
    }

    private Mailer to(FakeSmtp server) {
        return mailer(server.port(), "starttls", "app", "secret", server.certificate.toString(), Duration.ofSeconds(10));
    }

    private static Mailer capturing(String domain, String selector, String key) {
        return new Mailer(Optional.empty(), Optional.empty(), "", 0, "", "", "", "app@example.com", "", Duration.ofSeconds(5), 1, "", "", true,
                domain, selector, key);
    }

    @Test void sendsOverStartTlsAndReusesTheConnection() throws Exception {
        try (FakeSmtp server = new FakeSmtp(dir)) {
            Mailer mailer = to(server);
            String id = mailer.send(Mail.to("Ann Lee <ann@example.com>").cc("bob@example.com").bcc("eve@example.com")
                    .subject("Héllo wörld").text("line\n.dot\n..two\nend").replyTo("help@example.com"));
            mailer.send(Mail.to("ann@example.com").subject("again").html("<p>Hi <a href=\"https://x.test/a\">here</a></p>"));
            mailer.stop();

            assertEquals(1, server.connections.get(), "one connection for both");
            var first = server.delivered.get(0);
            assertEquals("app@example.com", first.from());
            assertEquals(List.of("ann@example.com", "bob@example.com", "eve@example.com"), first.to());
            assertTrue(first.message().contains("Message-ID: " + id));
            assertTrue(first.message().contains("Subject: =?utf-8?B?"), first.message());
            assertTrue(first.message().contains("To: \"Ann Lee\" <ann@example.com>"), first.message());
            assertFalse(first.message().contains("eve@"), "a blind copy is not named");
            assertTrue(first.message().contains("line\r\n.dot\r\n..two\r\nend\r\n"), first.message());
            var second = server.delivered.get(1).message();
            assertTrue(second.contains("multipart/alternative") && second.contains("Hi here (https://x.test/a)"), second);
            assertTrue(server.commands.indexOf("STARTTLS") < server.commands.stream().map(c -> c.startsWith("AUTH")).toList().indexOf(true),
                    "the password goes after TLS");
        }
    }

    @Test void logsInWithATokenAskedForEachTime() throws Exception {
        try (FakeSmtp server = new FakeSmtp(dir)) {
            Mailer mailer = new Mailer(Optional.empty(), Optional.of(() -> "fresh"), "localhost", server.port(), "", "app", "", "app@example.com",
                    "test.example", Duration.ofSeconds(10), 1, server.certificate.toString(), "", false, "", "", "");
            mailer.send(Mail.to("a@example.com").subject("s").text("t"));
            mailer.stop();
            assertEquals(1, server.delivered.size());
        }
    }

    @Test void oneRefusedRecipientMeansNothingIsSent() throws Exception {
        try (FakeSmtp server = new FakeSmtp(dir)) {
            Mailer mailer = to(server);
            MailException refused = assertThrows(MailException.class,
                    () -> mailer.send(Mail.to("ann@example.com", "nobody@example.com").subject("s").text("t")));
            assertTrue(refused.permanent());
            assertFalse(refused.getMessage().contains("nobody@"), refused.getMessage());
            assertTrue(server.delivered.isEmpty());
            mailer.send(Mail.to("ann@example.com").subject("s").text("t"));
            assertEquals(1, server.delivered.size());
            mailer.stop();
        }
    }

    @Test void neverWithoutTlsOrWithACertificateNobodyVouchesFor() throws Exception {
        try (FakeSmtp server = new FakeSmtp(dir)) {
            Mailer untrusting = mailer(server.port(), "starttls", "app", "secret", "", Duration.ofSeconds(10));
            assertThrows(MailException.class, () -> untrusting.send(Mail.to("a@example.com").subject("s").text("t")));
            server.offerStartTls = false;
            Mailer mailer = to(server);
            MailException e = assertThrows(MailException.class, () -> mailer.send(Mail.to("a@example.com").subject("s").text("t")));
            assertTrue(e.getMessage().contains("STARTTLS"), e.getMessage());
            assertTrue(server.commands.stream().noneMatch(c -> c.startsWith("AUTH") || c.startsWith("MAIL")));
        }
        assertThrows(IllegalStateException.class, () -> new Mailer(Optional.empty(), Optional.empty(), "mail.example.com", 25, "none", "app", "secret",
                "", "", Duration.ofSeconds(1), 1, "", "", false, "", "", ""));
    }

    @Test void aSilentServerIsGivenUpOn() throws Exception {
        try (FakeSmtp server = new FakeSmtp(dir)) {
            server.silent = true;
            Mailer mailer = mailer(server.port(), "starttls", "", "", "", Duration.ofMillis(500));
            long start = System.nanoTime();
            MailException e = assertThrows(MailException.class, () -> mailer.send(Mail.to("a@example.com").subject("s").text("t")));
            assertFalse(e.permanent());
            assertTrue(System.nanoTime() - start < Duration.ofSeconds(5).toNanos());
        }
    }

    /** Closing a TLS socket waits for the thread that writes to it, and that one waited for the server. */
    @Test void aServerThatStopsReadingIsGivenUpOn() throws Exception {
        try (FakeSmtp server = new FakeSmtp(dir)) {
            server.deaf = true;
            Mailer mailer = mailer(server.port(), "starttls", "app", "secret", server.certificate.toString(), Duration.ofSeconds(1));
            var sent = new java.util.concurrent.CompletableFuture<String>();
            Thread.ofVirtual().start(() -> {
                try {
                    sent.complete(mailer.send(Mail.to("a@example.com").subject("s").text("t").attach("a.bin", new byte[20_000_000])));
                } catch (RuntimeException e) {
                    sent.completeExceptionally(e);
                }
            });
            var e = assertThrows(java.util.concurrent.ExecutionException.class, () -> sent.get(15, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof MailException m && !m.permanent(), String.valueOf(e.getCause()));
        }
    }

    @Test void laterTriesAgainWhenTheServerIsBusy() throws Exception {
        try (FakeSmtp server = new FakeSmtp(dir)) {
            server.busy.set(1);
            Mailer mailer = to(server);
            mailer.later(Mail.to("a@example.com").subject("s").text("t"));
            mailer.stop();      // waits for it
            assertEquals(1, server.delivered.size());
        }
    }

    /** A name of 100 000 hard spaces, which a page and a mail both allow, once kept a thread busy for a minute. */
    @Test void textFromHtmlTakesNoLongerForOddInput() {
        assertEquals("a\nb\nc", Mime.plain("<p>a\u00a0 \u00a0<br> b</p><p>c</p>"));
        assertEquals("Hi & <you>\n\n- one\n- two\nsee it (https://x.se/?a=1&b=2) or https://y.se or this\n3 < 5", Mime.plain("""
                <html><head><title>no</title><style>p { }</style></head><body><!-- <p>no</p> -->
                <P>Hi &amp; &lt;you&gt;</P><ul><li>one<li class="x">two</ul>
                <a class='b' href="https://x.se/?a=1&amp;b=2">see <b>it</b></a> or <a href='https://y.se'>https://y.se</a> or <a href="/z">this</a><br>
                3 < 5<script>no("</p>")</script></body></html>"""));
        for (String odd : new String[] {"\u00a0", "&nbsp;", " ", "\n", "\t", "&", "<", "<a ", "<a href='", "<a href='x'>", "<a href=", "</a>",
                "<!--", "<br", "<li ", "<script>", "<p>", "</"}) {
            long started = System.nanoTime();
            Mime.plain("<p>Hello " + odd.repeat(200_000 / odd.length()) + "x</p>");
            assertTrue(System.nanoTime() - started < 3_000_000_000L, () -> "'" + odd + "' took " + (System.nanoTime() - started) / 1_000_000 + " ms");
        }
    }

    @Test void nothingTypedByAUserAddsAHeaderOrARecipient() {
        for (String bad : new String[] {"a@example.com\r\nBcc: x@evil.test", "a@example.com>\r\nRCPT TO:<x@evil.test", "a@b.test, c@d.test",
                "a@" + "\u00e9".repeat(10_000) + ".se", "Name\n<a@example.com>", "<a@example.com> <b@example.com>", "a b@example.com", "no-at-sign", "a@", "@b.test", "a@[127.0.0.1]"}) {
            assertThrows(IllegalArgumentException.class, () -> Mail.to(bad), bad);
        }
        Mail mail = Mail.to("a@example.com");
        assertThrows(IllegalArgumentException.class, () -> mail.subject("s\r\nBcc: x@evil.test"));
        assertThrows(IllegalArgumentException.class, () -> mail.header("X-A", "v\nBcc: x@evil.test"));
        assertThrows(IllegalArgumentException.class, () -> mail.header("Bcc", "x@evil.test"));
        assertThrows(IllegalArgumentException.class, () -> mail.header("X A:", "v"));
        assertThrows(IllegalArgumentException.class, () -> mail.attach("a\r\n.txt", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> mail.attach("a.txt", "text/plain\r\nX: y", new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> mail.unsubscribe("https://x.test/\r\nBcc: x"));
    }

    @Test void attachmentsPicturesAndLongValuesStayWithinTheLineLimits() {
        Mailer mailer = capturing("", "", "");
        mailer.send(Mail.to("a@bücher.example").subject("x".repeat(2000)).html("<img src=\"cid:logo\">" + "é".repeat(5000))
                .inline("logo", "logo.png", new byte[] {1, 2, 3}).attach("résumé.pdf", new byte[5000])
                .header("X-Long", "word ".repeat(400)).unsubscribe("https://example.com/u?t=1"));
        Sent sent = mailer.sent().getFirst();
        assertEquals("a@xn--bcher-kva.example", sent.recipients().getFirst());
        String raw = sent.raw();
        for (String line : raw.split("\r\n")) assertTrue(line.length() <= 998 && line.chars().allMatch(c -> c < 127), line);
        assertTrue(raw.contains("multipart/mixed") && raw.contains("multipart/alternative") && raw.contains("multipart/related"), raw);
        assertTrue(raw.contains("Content-ID: <logo>") && raw.contains("filename*=utf-8''r%C3%A9sum%C3%A9.pdf"), raw);
        assertTrue(raw.contains("List-Unsubscribe-Post: List-Unsubscribe=One-Click"));
        assertFalse(raw.replace("\r\n", "").contains("\n"), "no bare line feed");
    }

    /** A form lets a visitor type both. A server may refuse, or cut, a line of more than 998 characters. */
    @Test void noNameOrSubjectMakesALineTooLong() {
        Mailer mailer = capturing("", "", "");
        String name = "\u00e9".repeat(700) + ".pdf";
        mailer.send(Mail.to("a@example.com").subject("a" + " ".repeat(2000) + "b").text("t").attach(name, new byte[3]));
        String raw = mailer.sent().getFirst().raw();
        for (String line : raw.split("\r\n")) assertTrue(line.length() <= 998, () -> line.length() + ": " + line.substring(0, 60));
        StringBuilder parts = new StringBuilder();
        var part = Pattern.compile("filename\\*(\\d+)\\*=([^;\r]*)").matcher(raw);
        for (int i = 0; part.find(); i++) {
            assertEquals(i, Integer.parseInt(part.group(1)));
            parts.append(part.group(2));
        }
        assertEquals("utf-8''" + name, java.net.URLDecoder.decode(parts.toString(), StandardCharsets.UTF_8));
        String subject = raw.substring(raw.indexOf("Subject: ") + 9, raw.indexOf("Message-ID: "));
        var decoded = new java.io.ByteArrayOutputStream();
        var word = Pattern.compile("=\\?utf-8\\?B\\?([^?]*)\\?=").matcher(subject);
        while (word.find()) decoded.writeBytes(Base64.getDecoder().decode(word.group(1)));
        assertEquals("a" + " ".repeat(2000) + "b", decoded.toString(StandardCharsets.UTF_8));
    }

    @Test void textFromHtmlTakesWhatABrowserTakes() {
        assertEquals("a&#abc;b A A", Mime.plain("<p>a&#abc;b &#65; &#X41;</p>"));      // once a NumberFormatException, and nothing was sent
        assertEquals("before after see (https://x.se/)",
                Mime.plain("<p>before <img alt=\"5 > 4\" src='a.png'>after <a title='a > b' href=\"https://x.se/\">see</a></p>"));
        assertEquals("don't stop", Mime.plain("<p don't>don't <b>stop</b></p>"));
    }

    @Test void theDkimSignatureVerifies() throws Exception {
        for (String algorithm : new String[] {"RSA", "Ed25519"}) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
            if (algorithm.equals("RSA")) generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            Path key = dir.resolve(algorithm + ".pem");
            Files.writeString(key, "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(pair.getPrivate().getEncoded())
                    + "\n-----END PRIVATE KEY-----\n");
            Mailer mailer = capturing("example.com", "s1", key.toString());
            mailer.send(Mail.to("a@example.com").subject("A  long   subject " + "word ".repeat(40)).text("body  with   spaces \n\n\n"));
            String raw = mailer.sent().getFirst().raw();

            int split = raw.indexOf("\r\n\r\n");
            List<String> headers = List.of(raw.substring(0, split).split("\r\n(?![ \t])"));
            String signature = headers.stream().filter(h -> h.startsWith("DKIM-Signature:")).findFirst().orElseThrow();
            var tags = new java.util.HashMap<String, String>();
            for (String tag : signature.substring(15).replaceAll("\\s", "").split(";")) tags.put(tag.split("=", 2)[0], tag.split("=", 2)[1]);
            byte[] body = Dkim.relaxedBody(raw.substring(split + 4).getBytes(StandardCharsets.UTF_8));
            assertEquals(Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(body)), tags.get("bh"));
            StringBuilder data = new StringBuilder();
            var used = new java.util.HashSet<String>();
            for (String name : tags.get("h").split(":")) {
                headers.stream().filter(h -> h.regionMatches(true, 0, name + ":", 0, name.length() + 1) && used.add(name)).findFirst()
                        .ifPresent(h -> data.append(Dkim.relaxed(name, h.substring(name.length() + 1))).append("\r\n"));
                used.add(name);
            }
            String unsigned = signature.substring(15).replaceAll("(?s)\\bb=(?!h).*$", "b=");
            data.append(Dkim.relaxed("DKIM-Signature", unsigned));
            byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
            Signature verify = Signature.getInstance(algorithm.equals("RSA") ? "SHA256withRSA" : "Ed25519");
            verify.initVerify(KeyFactory.getInstance(algorithm).generatePublic(new java.security.spec.X509EncodedKeySpec(pair.getPublic().getEncoded())));
            verify.update(algorithm.equals("RSA") ? bytes : MessageDigest.getInstance("SHA-256").digest(bytes));
            assertTrue(verify.verify(Base64.getDecoder().decode(tags.get("b"))), algorithm);
        }
    }
}
