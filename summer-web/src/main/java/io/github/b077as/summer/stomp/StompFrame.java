package io.github.b077as.summer.stomp;

import java.util.LinkedHashMap;
import java.util.Map;

/** One STOMP 1.2 frame, as the text of one WebSocket message. */
record StompFrame(String command, Map<String, String> headers, String body) {
    private static final int MAX_HEADERS = 32;

    /** @return null for a heartbeat, which is nothing but line ends */
    static StompFrame parse(String text) {
        int at = 0;
        while (at < text.length() && (text.charAt(at) == '\n' || text.charAt(at) == '\r')) at++;
        if (at == text.length()) return null;
        int end = text.indexOf('\n', at);
        if (end < 0) throw new IllegalArgumentException("no end of the command");
        String command = line(text, at, end);
        boolean escaped = !command.equals("CONNECT");
        Map<String, String> headers = new LinkedHashMap<>();
        while (true) {
            at = end + 1;
            end = text.indexOf('\n', at);
            if (end < 0) throw new IllegalArgumentException("the headers do not end");
            String line = line(text, at, end);
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon <= 0) throw new IllegalArgumentException("a header without a name");
            if (headers.size() == MAX_HEADERS) throw new IllegalArgumentException("too many headers");
            String name = line.substring(0, colon);
            String value = line.substring(colon + 1);
            // the first of a repeated header counts
            headers.putIfAbsent(escaped ? unescape(name) : name, escaped ? unescape(value) : value);
        }
        int nul = text.indexOf('\0', end + 1);
        if (nul < 0) throw new IllegalArgumentException("the body does not end");
        if (text.indexOf('\0') < nul) throw new IllegalArgumentException("NUL before the body");
        for (int i = nul + 1; i < text.length(); i++) {
            if (text.charAt(i) != '\n' && text.charAt(i) != '\r') throw new IllegalArgumentException("one frame to a message");
        }
        return new StompFrame(command, headers, text.substring(end + 1, nul));
    }

    String text() {
        StringBuilder out = new StringBuilder(command).append('\n');
        boolean escaped = !command.equals("CONNECTED");
        headers.forEach((name, value) -> out.append(escaped ? escape(name) : name).append(':')
                .append(escaped ? escape(value) : value).append('\n'));
        return out.append('\n').append(body).append('\0').toString();
    }

    private static String line(String text, int from, int to) {
        return text.substring(from, to > from && text.charAt(to - 1) == '\r' ? to - 1 : to);
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n").replace(":", "\\c");
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            if (++i == s.length()) throw new IllegalArgumentException("half an escape");
            switch (s.charAt(i)) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case 'c' -> out.append(':');
                case '\\' -> out.append('\\');
                default -> throw new IllegalArgumentException("unknown escape");
            }
        }
        return out.toString();
    }
}
