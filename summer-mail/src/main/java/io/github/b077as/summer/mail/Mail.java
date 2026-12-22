package io.github.b077as.summer.mail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A message being written.
 *
 * <pre>{@code
 * mailer.send(Mail.to(user.email()).subject("Welcome").page(new Welcome(user.name())).attach(Path.of("terms.pdf")));
 * }</pre>
 *
 * With HTML and no {@link #text}, the plain-text part is made from the HTML. Every address, header and file name is checked,
 * so that a value a user typed cannot add a header or a recipient.
 */
public final class Mail {
    private static final Pattern HEADER = Pattern.compile("[A-Za-z][A-Za-z0-9\\-]{0,70}");
    private static final Pattern TYPE = Pattern.compile("[A-Za-z0-9!#$&^_.+\\-]+/[A-Za-z0-9!#$&^_.+\\-]+");
    private static final Pattern CONTENT_ID = Pattern.compile("[A-Za-z0-9._\\-]{1,100}");
    /** Written by the library, so a second one would contradict it. */
    private static final List<String> OWN = List.of("from", "to", "cc", "bcc", "reply-to", "subject", "date", "message-id", "mime-version",
            "content-type", "content-transfer-encoding", "dkim-signature", "in-reply-to", "references", "list-unsubscribe", "list-unsubscribe-post");

    record Part(String name, String type, byte[] data, String contentId) { }

    final List<Address> to = new ArrayList<>();
    final List<Address> cc = new ArrayList<>();
    final List<Address> bcc = new ArrayList<>();
    final List<Address> replyTo = new ArrayList<>();
    final Map<String, String> headers = new LinkedHashMap<>();
    final List<Part> attachments = new ArrayList<>();
    final List<Part> inline = new ArrayList<>();
    Address from;
    String subject;
    String text;
    String html;
    Object page;
    Locale lang = Locale.ENGLISH;
    String unsubscribe;
    String inReplyTo;

    private Mail() { }

    public static Mail to(String... addresses) {
        Mail mail = new Mail();
        add(mail.to, addresses);
        return mail;
    }

    private static void add(List<Address> list, String... addresses) {
        for (String a : addresses) list.add(Address.of(a));
    }

    /** Instead of {@code mail.from}. */
    public Mail from(String address) {
        from = Address.of(address);
        return this;
    }

    public Mail cc(String... addresses) {
        add(cc, addresses);
        return this;
    }

    /** Receives it without being named in it. */
    public Mail bcc(String... addresses) {
        add(bcc, addresses);
        return this;
    }

    public Mail replyTo(String... addresses) {
        add(replyTo, addresses);
        return this;
    }

    public Mail subject(String subject) {
        this.subject = line(subject, "the subject");
        return this;
    }

    public Mail text(String text) {
        this.text = text;
        return this;
    }

    /** HTML you already have. Values in it are yours to escape: {@link #page} does that by itself. */
    public Mail html(String html) {
        this.html = html;
        return this;
    }

    /** A {@code @View} record of the application, rendered by summer-pages. */
    public Mail page(Object view) {
        this.page = view;
        return this;
    }

    /** The language of the page's messages and dates. English unless said. */
    public Mail lang(Locale locale) {
        this.lang = locale;
        return this;
    }

    public Mail attach(Path file) {
        return attach(file.getFileName().toString(), read(file));
    }

    public Mail attach(String name, byte[] data) {
        return attach(name, typeOf(name), data);
    }

    public Mail attach(String name, String contentType, byte[] data) {
        attachments.add(new Part(line(name, "a file name"), type(contentType), data.clone(), null));
        return this;
    }

    /** A picture the HTML shows with {@code <img src="cid:logo">}. */
    public Mail inline(String contentId, Path file) {
        return inline(contentId, file.getFileName().toString(), read(file));
    }

    public Mail inline(String contentId, String name, byte[] data) {
        if (!CONTENT_ID.matcher(contentId).matches()) throw new IllegalArgumentException("a content id is letters, digits, . _ and -");
        inline.add(new Part(line(name, "a file name"), typeOf(name), data.clone(), contentId));
        return this;
    }

    /** Any further header. Those the library writes itself are refused. */
    public Mail header(String name, String value) {
        if (!HEADER.matcher(name).matches() || OWN.contains(name.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("not a header that can be added: " + name.replaceAll("[^A-Za-z0-9\\-]", "?"));
        }
        headers.put(name, line(value, "a header"));
        return this;
    }

    /**
     * For mail people did not ask for one at a time: an {@code https} address that unsubscribes on a {@code POST} with no
     * login, which mail programs offer as a button ({@code List-Unsubscribe}, RFC 8058). Large providers require it.
     */
    public Mail unsubscribe(String url) {
        if (!url.startsWith("https://") || url.chars().anyMatch(c -> c <= 32 || c >= 127 || c == '<' || c == '>')) {
            throw new IllegalArgumentException("unsubscribe takes an https URL");
        }
        this.unsubscribe = url;
        return this;
    }

    /** The {@code Message-ID} of the message this answers, as {@link Mailer#send} returned it. */
    public Mail inReplyTo(String messageId) {
        if (!messageId.startsWith("<") || !messageId.endsWith(">") || messageId.chars().anyMatch(c -> c <= 32 || c >= 127)) {
            throw new IllegalArgumentException("a message id looks like <id@domain>");
        }
        this.inReplyTo = messageId;
        return this;
    }

    private static String line(String value, String what) {
        if (value.chars().anyMatch(c -> c != '\t' && Character.isISOControl(c) || c == 0x2028 || c == 0x2029)) {
            throw new IllegalArgumentException(what + " cannot hold a line break or control character");
        }
        return value;
    }

    private static String type(String contentType) {
        if (!TYPE.matcher(contentType).matches()) throw new IllegalArgumentException("not a content type");
        return contentType;
    }

    private static byte[] read(Path file) {
        try {
            return Files.readAllBytes(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String typeOf(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return switch (lower.substring(lower.lastIndexOf('.') + 1)) {
            case "pdf" -> "application/pdf";
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "txt" -> "text/plain";
            case "csv" -> "text/csv";
            case "html" -> "text/html";
            case "json" -> "application/json";
            case "zip" -> "application/zip";
            case "ics" -> "text/calendar";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            default -> "application/octet-stream";
        };
    }
}
