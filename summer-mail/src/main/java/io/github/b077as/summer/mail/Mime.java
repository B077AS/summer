package io.github.b077as.summer.mail;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/** Writes a message as RFC 5322 and MIME say. Only ASCII comes out, except addresses that are not ASCII themselves. */
final class Mime {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ROOT);
    private static final byte[] CRLF = {'\r', '\n'};
    private static final String SPACES = " ".repeat(50);

    /** A header, its value already folded. */
    record Header(String name, String value) { }

    record Message(List<Header> headers, byte[] body) { }

    private Mime() { }

    static Message write(Mail mail, Address from, String messageId, ZonedDateTime now, String html, String text) {
        List<Header> headers = new ArrayList<>();
        headers.add(new Header("Date", DATE.format(now)));
        headers.add(new Header("From", addresses(List.of(from))));
        if (!mail.to.isEmpty()) headers.add(new Header("To", addresses(mail.to)));
        if (!mail.cc.isEmpty()) headers.add(new Header("Cc", addresses(mail.cc)));
        if (!mail.replyTo.isEmpty()) headers.add(new Header("Reply-To", addresses(mail.replyTo)));
        headers.add(new Header("Subject", unstructured(mail.subject, 9)));
        headers.add(new Header("Message-ID", messageId));
        if (mail.inReplyTo != null) {
            headers.add(new Header("In-Reply-To", mail.inReplyTo));
            headers.add(new Header("References", mail.inReplyTo));
        }
        if (mail.unsubscribe != null) {
            headers.add(new Header("List-Unsubscribe", "<" + mail.unsubscribe + ">"));
            headers.add(new Header("List-Unsubscribe-Post", "List-Unsubscribe=One-Click"));
        }
        mail.headers.forEach((name, value) -> headers.add(new Header(name, unstructured(value, name.length() + 2))));
        headers.add(new Header("MIME-Version", "1.0"));

        Entity body = content(mail, html, text);
        headers.addAll(body.headers);
        return new Message(headers, body.body);
    }

    static byte[] join(Message message) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(message.body.length + 1024);
        write(out, message.headers, message.body);
        return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, List<Header> headers, byte[] body) {
        for (Header h : headers) {
            out.writeBytes((h.name + ": " + h.value).getBytes(StandardCharsets.UTF_8));
            out.writeBytes(CRLF);
        }
        out.writeBytes(CRLF);
        out.writeBytes(body);
    }

    // ------------------------------------------------------------------ parts

    private record Entity(List<Header> headers, byte[] body) { }

    private static Entity content(Mail mail, String html, String text) {
        Entity main = text == null ? null : textPart("plain", text);
        if (html != null) {
            Entity rich = textPart("html", html);
            if (!mail.inline.isEmpty()) {
                List<Entity> related = new ArrayList<>(List.of(rich));
                for (Mail.Part part : mail.inline) related.add(filePart(part, "inline"));
                rich = multipart("related", related);
            }
            main = main == null ? rich : multipart("alternative", List.of(main, rich));
        }
        if (mail.attachments.isEmpty()) return main;
        List<Entity> all = new ArrayList<>(List.of(main));
        for (Mail.Part part : mail.attachments) all.add(filePart(part, "attachment"));
        return multipart("mixed", all);
    }

    private static Entity textPart(String kind, String text) {
        return new Entity(List.of(new Header("Content-Type", "text/" + kind + "; charset=utf-8"),
                new Header("Content-Transfer-Encoding", "quoted-printable")), quotedPrintable(text));
    }

    private static Entity filePart(Mail.Part part, String disposition) {
        List<Header> headers = new ArrayList<>();
        headers.add(new Header("Content-Type", part.type()));
        headers.add(new Header("Content-Transfer-Encoding", "base64"));
        headers.add(new Header("Content-Disposition", disposition + ";\r\n " + fileName(part.name())));
        if (part.contentId() != null) headers.add(new Header("Content-ID", "<" + part.contentId() + ">"));
        return new Entity(headers, Base64.getMimeEncoder().encode(part.data()));
    }

    /** RFC 2231 for names that are not plain ASCII, with a readable stand-in for programs that do not know it. */
    private static String fileName(String name) {
        String plain = name.replaceAll("[^A-Za-z0-9._ \\-]", "_");
        if (plain.length() > 60) plain = plain.substring(plain.length() - 60);
        String out = "filename=\"" + plain + "\"";
        if (plain.equals(name)) return out;
        List<String> encoded = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            if (line.length() > 700) {          // a line of a message holds 998 characters: RFC 2231 goes on in the next
                encoded.add(line.toString());
                line.setLength(0);
            }
            if (Character.isLetterOrDigit(b) || b == '.' || b == '-' || b == '_') line.append((char) b);
            else line.append('%').append(String.format("%02X", b & 0xff));
        }
        if (encoded.isEmpty()) return out + ";\r\n filename*=utf-8''" + line;
        encoded.add(line.toString());
        StringBuilder all = new StringBuilder(out);
        for (int i = 0; i < encoded.size(); i++) all.append(";\r\n filename*").append(i).append("*=").append(i == 0 ? "utf-8''" : "").append(encoded.get(i));
        return all.toString();
    }

    private static Entity multipart(String kind, List<Entity> parts) {
        // "=_" cannot occur in quoted-printable or base64 text, so no content can end a part early
        String boundary = "=_" + Long.toHexString(ThreadLocalRandom.current().nextLong()) + Long.toHexString(ThreadLocalRandom.current().nextLong());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Entity part : parts) {
            out.writeBytes(("--" + boundary + "\r\n").getBytes(StandardCharsets.US_ASCII));
            write(out, part.headers, part.body);
            out.writeBytes(CRLF);
        }
        out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII));
        return new Entity(List.of(new Header("Content-Type", "multipart/" + kind + ";\r\n boundary=\"" + boundary + "\"")), out.toByteArray());
    }

    static byte[] quotedPrintable(String text) {
        byte[] in = text.replace("\r\n", "\n").replace('\r', '\n').getBytes(StandardCharsets.UTF_8);
        StringBuilder out = new StringBuilder(in.length + in.length / 8);
        int column = 0;
        for (int i = 0; i < in.length; i++) {
            byte b = in[i];
            if (b == '\n') {
                out.append("\r\n");
                column = 0;
                continue;
            }
            boolean atEnd = i + 1 == in.length || in[i + 1] == '\n';
            boolean literal = b > 32 && b < 127 && b != '=' || (b == ' ' || b == '\t') && !atEnd;
            int width = literal ? 1 : 3;
            if (column + width > 75) {
                out.append("=\r\n");
                column = 0;
            }
            if (literal) out.append((char) b);
            else out.append('=').append(Character.toUpperCase(Character.forDigit(b >> 4 & 15, 16))).append(Character.toUpperCase(Character.forDigit(b & 15, 16)));
            column += width;
        }
        out.append("\r\n");
        return out.toString().getBytes(StandardCharsets.US_ASCII);
    }

    // ------------------------------------------------------------------ headers

    private static String addresses(List<Address> list) {
        StringBuilder out = new StringBuilder();
        for (Address a : list) {
            if (!out.isEmpty()) out.append(",\r\n ");
            if (a.name().isEmpty()) out.append(a.mailbox());
            else out.append(phrase(a.name())).append(" <").append(a.mailbox()).append('>');
        }
        return out.toString();
    }

    private static String phrase(String name) {
        if (name.length() < 60 && name.chars().allMatch(c -> c >= 32 && c < 127) && !name.contains("=?")) {
            return "\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        return encodedWords(name);
    }

    /** Free text: as it is where that is safe, folded at spaces, else as encoded words. */
    static String unstructured(String value, int used) {
        // a line is folded before a word, so a long run of spaces would make a line longer than a message may have
        if (!value.chars().allMatch(c -> c >= 32 && c < 127 || c == '\t') || value.contains("=?") || value.contains(SPACES)) return encodedWords(value);
        StringBuilder out = new StringBuilder();
        int column = used;
        String[] words = value.split(" ", -1);
        for (int i = 0; i < words.length; i++) {
            if (words[i].length() > 900) return encodedWords(value);
            if (i > 0) {
                if (column + words[i].length() + 1 > 76 && !words[i].isEmpty()) {
                    out.append("\r\n");
                    column = 0;
                }
                out.append(' ');
                column++;
            }
            out.append(words[i]);
            column += words[i].length();
        }
        return out.toString();
    }

    private static String encodedWords(String value) {
        StringBuilder out = new StringBuilder();
        ByteArrayOutputStream word = new ByteArrayOutputStream();
        value.codePoints().forEach(c -> {
            byte[] bytes = Character.toString(c).getBytes(StandardCharsets.UTF_8);
            if (word.size() + bytes.length > 39) encodedWord(out, word);    // never splits a character
            word.writeBytes(bytes);
        });
        encodedWord(out, word);
        return out.toString();
    }

    private static void encodedWord(StringBuilder out, ByteArrayOutputStream word) {
        if (word.size() == 0) return;
        if (!out.isEmpty()) out.append("\r\n ");
        out.append("=?utf-8?B?").append(Base64.getEncoder().encodeToString(word.toByteArray())).append("?=");
        word.reset();
    }

    // ------------------------------------------------------------------ plain text from HTML

    private static final Pattern HREF = Pattern.compile("(?is)\\bhref\\s*=\\s*([\"'])(.*?)\\1");
    private static final Pattern ENTITY = Pattern.compile("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos|nbsp);");

    /**
     * What a reader without HTML is shown: the text, links with their addresses. One pass, never back: patterns for whole
     * tags looked from every {@code <} to the end of the text.
     */
    static String plain(String html) {
        StringBuilder out = new StringBuilder(html.length());
        String link = null;
        int label = 0;
        for (int i = 0; i < html.length(); ) {
            char c = html.charAt(i);
            char next = i + 1 < html.length() ? html.charAt(i + 1) : ' ';
            if (c != '<' || !(next == '!' || next == '/' || next == '?' || next >= 'a' && next <= 'z' || next >= 'A' && next <= 'Z')) {
                boolean space = c == ' ' || c >= '\t' && c <= '\r';
                if (!space) out.append(c);
                else if (out.isEmpty() || out.charAt(out.length() - 1) != ' ') out.append(' ');
                i++;
                continue;
            }
            boolean comment = html.startsWith("<!--", i);
            int end = comment ? html.indexOf("-->", i) : tagEnd(html, i);
            if (end < 0) break;              // a browser shows nothing of it either
            String tag = html.substring(i + 1, end);
            i = end + (comment ? 3 : 1);
            if (comment) continue;
            int length = 1;
            while (length < tag.length() && Character.isLetterOrDigit(tag.charAt(length))) length++;
            String name = tag.substring(0, length).toLowerCase(java.util.Locale.ROOT);
            switch (name) {
                case "head", "style", "script", "title" -> {
                    String close = "</" + name;
                    while (i < html.length() && !html.regionMatches(true, i, close, 0, close.length())) i++;
                }
                case "br", "/p", "/div", "/tr", "/h1", "/h2", "/h3", "/h4", "/h5", "/h6", "/table", "/ul", "/ol" -> out.append('\n');
                case "li" -> out.append("\n- ");
                case "a" -> {
                    var href = HREF.matcher(tag);
                    link = href.find() && (href.group(2).startsWith("http:") || href.group(2).startsWith("https:")) ? href.group(2) : null;
                    label = out.length();
                }
                case "/a" -> {
                    if (link != null) {
                        String text = out.substring(label).strip();
                        if (text.isEmpty()) out.append(link);
                        else if (!text.equals(link)) out.append(" (").append(link).append(')');
                    }
                    link = null;
                }
                default -> { }
            }
        }
        String s = ENTITY.matcher(out).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(entity(m.group(1))));
        return trimmed(s).replaceAll("\n{3,}", "\n\n").strip();
    }

    /** The {@code >} that ends a tag, not one in a quoted value; -1 when there is none. */
    private static int tagEnd(String html, int from) {
        char quote = 0;
        char last = 0;
        for (int i = from + 1; i < html.length(); i++) {
            char c = html.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '>') {
                return i;
            } else if ((c == '"' || c == '\'') && last == '=') {
                quote = c;
            }
            if (c > ' ') last = c;
        }
        return -1;
    }

    /** Without the space around line ends. A pattern would look at a long run of spaces once from each of them. */
    private static String trimmed(String s) {
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int from = 0;
            int to = line.length();
            if (i > 0) while (from < to && (line.charAt(from) == ' ' || line.charAt(from) == '\t')) from++;
            if (i < lines.length - 1) while (to > from && " \t\u00a0".indexOf(line.charAt(to - 1)) >= 0) to--;
            if (i > 0) out.append('\n');
            out.append(line, from, to);
        }
        return out.toString();
    }

    private static String entity(String name) {
        return switch (name) {
            case "amp" -> "&";
            case "lt" -> "<";
            case "gt" -> ">";
            case "quot" -> "\"";
            case "apos" -> "'";
            case "nbsp" -> "\u00a0";
            default -> {
                int code = name.charAt(1) == 'x' || name.charAt(1) == 'X' ? Integer.parseInt(name.substring(2), 16) : Integer.parseInt(name.substring(1));
                yield Character.isValidCodePoint(code) ? Character.toString(code) : "";
            }
        };
    }
}
