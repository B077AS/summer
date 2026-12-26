package io.github.b077as.summer.http;

import java.nio.charset.StandardCharsets;

/**
 * Strict HTTP/1.1 request-head parser (RFC 9112). Principle: <b>reject, never repair</b>. A message that two parsers could read
 * differently is how request smuggling happens, so every ambiguity is a 400 and the connection is closed.
 *
 * Rejected on purpose: bare LF line endings, obsolete line folding, whitespace before the colon, control characters,
 * more than one space between request-line parts, duplicate Content-Length or Host, Content-Length together with
 * Transfer-Encoding, any Transfer-Encoding other than exactly {@code chunked}, fragments in the target, a Host that
 * contradicts an absolute-form target, unknown methods ({@code 501}) and unknown versions ({@code 505}).
 * One empty line before the request line is tolerated, as RFC 9112 section 2.2 asks.
 */
final class Http1Parser {
    private Http1Parser() {}

    /**
     * @return head length in bytes if {@code b[off..end)} contains a complete head (and fills {@code out}); 0 if more bytes are needed
     * @throws ParseException for anything malformed or over a limit
     */
    static int parseHead(byte[] b, int off, int end, ServerConfig cfg, ParsedHead out) throws ParseException {
        int pos = off;
        // one tolerated leading CRLF
        if (end - pos >= 2 && b[pos] == '\r' && b[pos + 1] == '\n') pos += 2;
        else if (end - pos >= 1 && b[pos] == '\r' && end - pos == 1) return 0;
        int headStart = pos;

        // ---- request line
        int lineEnd = findCrlf(b, pos, end, cfg.maxRequestLine, 414, "request line too long");
        if (lineEnd < 0) return 0;
        parseRequestLine(b, pos, lineEnd, out);
        pos = lineEnd + 2;

        // ---- header fields
        boolean sawHost = false, sawCl = false, sawTe = false, sawExpect = false;
        String hostValue = null;
        int budget = cfg.maxHeaderBytes - (pos - headStart);
        while (true) {
            if (pos >= end) return 0;
            if (b[pos] == '\r') {                      // blank line = end of head
                if (pos + 1 >= end) return 0;
                if (b[pos + 1] != '\n') throw new ParseException(400, "bare CR");
                pos += 2;
                break;
            }
            int le = findCrlf(b, pos, end, Math.min(budget, cfg.maxHeaderBytes), 431, "request header fields too large");
            if (le < 0) return 0;
            budget -= (le + 2 - pos);
            if (budget < 0) throw new ParseException(431, "request header fields too large");
            if (out.headers.size() >= cfg.maxHeaderCount) throw new ParseException(431, "too many header fields");
            if (b[pos] == ' ' || b[pos] == '\t') throw new ParseException(400, "obsolete line folding");

            int colon = pos;
            while (colon < le && b[colon] != ':') {
                if (!HeaderChars.isTokenChar(b[colon] & 0xFF)) throw new ParseException(400, "invalid character in header name");
                colon++;
            }
            if (colon == le) throw new ParseException(400, "header line without colon");
            if (colon == pos) throw new ParseException(400, "empty header name");
            int vs = colon + 1, ve = le;
            while (vs < ve && (b[vs] == ' ' || b[vs] == '\t')) vs++;
            while (ve > vs && (b[ve - 1] == ' ' || b[ve - 1] == '\t')) ve--;
            for (int i = vs; i < ve; i++) if (!HeaderChars.isValueByte(b[i])) throw new ParseException(400, "control character in header value");

            String name = lowerAscii(b, pos, colon - pos);
            String value = new String(b, vs, ve - vs, StandardCharsets.ISO_8859_1);
            switch (name) {
                case "host" -> {
                    if (sawHost) throw new ParseException(400, "duplicate Host");
                    sawHost = true; hostValue = value;
                    if (!validHost(value)) throw new ParseException(400, "invalid Host");
                }
                case "content-length" -> {
                    if (sawCl) throw new ParseException(400, "duplicate Content-Length");
                    sawCl = true;
                    out.contentLength = parseContentLength(value, cfg, out.mayBeLarge);
                }
                case "transfer-encoding" -> {
                    if (sawTe) throw new ParseException(400, "duplicate Transfer-Encoding");
                    sawTe = true;
                    if (!value.equalsIgnoreCase("chunked")) throw new ParseException(501, "unsupported transfer coding");
                    out.chunked = true;
                }
                case "connection" -> applyConnection(value, out);
                case "expect" -> {
                    if (sawExpect) throw new ParseException(400, "duplicate Expect");
                    sawExpect = true;
                    if (!value.equalsIgnoreCase("100-continue")) throw new ParseException(417, "unsupported expectation");
                    out.expectContinue = true;
                }
                default -> { }
            }
            out.headers.add(name, value);
            pos = le + 2;
        }

        if (sawCl && sawTe) throw new ParseException(400, "both Content-Length and Transfer-Encoding");
        if (sawTe && out.http10) throw new ParseException(400, "Transfer-Encoding in an HTTP/1.0 request");
        if (!out.http10 && !sawHost) throw new ParseException(400, "missing Host");
        if (out.absoluteAuthority != null && sawHost && !out.absoluteAuthority.equalsIgnoreCase(hostValue))
            throw new ParseException(400, "Host does not match the request target");
        // "close" always wins, whichever Connection header carried it; HTTP/1.0 needs an explicit keep-alive
        out.keepAlive = !out.closeToken && (out.http10 ? out.keepAliveToken : true);
        out.length = pos - off;
        return out.length;
    }

    /**
     * Host = host [ ":" port ] per RFC 3986, deliberately narrower: a reg-name may only use letters, digits and {@code - . _ ~}
     * (plus percent-escapes), an IP literal is bracketed hex/colon/dot, the port is 1 to 5 digits up to 65535. The Host value feeds
     * virtual-host routing, redirects and cache keys, so every other byte (non-ASCII, quotes, backticks, a trailing colon, a comma list) is refused.
     * Differential testing against Jetty found the loose check that this replaces.
     */
    static boolean validHost(String v) {
        int n = v.length();
        if (n == 0) return true;
        int i = 0;
        if (v.charAt(0) == '[') {
            int close = v.indexOf(']');
            if (close < 2) return false;
            for (int k = 1; k < close; k++) {
                char c = v.charAt(k);
                if (!(Character.digit(c, 16) >= 0 && c < 128) && c != ':' && c != '.') return false;
            }
            i = close + 1;
        } else {
            while (i < n && v.charAt(i) != ':') {
                char c = v.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~';
                if (c == '%') {
                    if (i + 2 >= n) return false;
                    if (Character.digit(v.charAt(i + 1), 16) < 0 || Character.digit(v.charAt(i + 2), 16) < 0) return false;
                    i += 3;
                    continue;
                }
                if (!ok) return false;
                i++;
            }
            if (i == 0) return false;
        }
        if (i == n) return true;
        if (v.charAt(i) != ':') return false;
        int len = n - i - 1;
        if (len < 1 || len > 5) return false;
        int port = 0;
        for (int k = i + 1; k < n; k++) {
            char c = v.charAt(k);
            if (c < '0' || c > '9') return false;
            port = port * 10 + (c - '0');
        }
        return port <= 65535;
    }

    private static void applyConnection(String value, ParsedHead out) {
        for (String t : value.split(",")) {
            String tok = t.trim();
            if (tok.equalsIgnoreCase("close")) out.closeToken = true;
            else if (tok.equalsIgnoreCase("keep-alive")) out.keepAliveToken = true;
        }
    }

    private static long parseContentLength(String v, ServerConfig cfg, boolean mayBeLarge) throws ParseException {
        if (v.isEmpty() || v.length() > 18) throw new ParseException(400, "invalid Content-Length");
        if (v.length() > 1 && v.charAt(0) == '0') throw new ParseException(400, "Content-Length with leading zeros");   // parsers that read '010' as octal disagree with ours
        long n = 0;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (c < '0' || c > '9') throw new ParseException(400, "invalid Content-Length");
            n = n * 10 + (c - '0');
        }
        if (n > cfg.maxBodyBytes && !mayBeLarge) throw new ParseException(413, "body too large");
        return n;
    }

    private static void parseRequestLine(byte[] b, int s, int e, ParsedHead out) throws ParseException {
        int sp1 = indexOf(b, s, e, ' ');
        if (sp1 <= s) throw new ParseException(400, "malformed request line");
        for (int i = s; i < sp1; i++) if (!HeaderChars.isTokenChar(b[i] & 0xFF)) throw new ParseException(400, "invalid method");
        Method m = Method.parse(b, s, sp1 - s);
        if (m == null) throw new ParseException(501, "method not implemented");

        int sp2 = indexOf(b, sp1 + 1, e, ' ');
        if (sp2 <= sp1 + 1) throw new ParseException(400, "malformed request line");
        for (int i = sp1 + 1; i < sp2; i++) {
            int c = b[i] & 0xFF;
            if (c <= 0x20 || c >= 0x7F) throw new ParseException(400, "invalid character in request target");
            if (c == '#') throw new ParseException(400, "fragment in request target");
        }
        // version: exactly HTTP/1.0 or HTTP/1.1
        int vl = e - (sp2 + 1);
        if (vl != 8 || b[sp2 + 1] != 'H' || b[sp2 + 2] != 'T' || b[sp2 + 3] != 'T' || b[sp2 + 4] != 'P' || b[sp2 + 5] != '/' || b[sp2 + 7] != '.')
            throw new ParseException(400, "malformed HTTP version");
        char major = (char) b[sp2 + 6], minor = (char) b[sp2 + 8];
        if (major < '0' || major > '9' || minor < '0' || minor > '9') throw new ParseException(400, "malformed HTTP version");
        if (major != '1' || (minor != '0' && minor != '1')) throw new ParseException(505, "HTTP version not supported");
        out.http10 = minor == '0';
        out.method = m;

        String target = new String(b, sp1 + 1, sp2 - sp1 - 1, StandardCharsets.ISO_8859_1);
        if (backslashInPath(target)) throw new ParseException(400, "backslash in the path");
        out.target = target;
        if (target.charAt(0) == '/') {
            splitQuery(target, out);
        } else if (target.equals("*")) {
            if (m != Method.OPTIONS) throw new ParseException(400, "asterisk-form is only valid for OPTIONS");
            out.rawPath = "*";
        } else {
            // absolute-form: http(s)://authority/path
            int schemeEnd = target.indexOf("://");
            if (schemeEnd <= 0) throw new ParseException(400, "invalid request target");
            String scheme = target.substring(0, schemeEnd);
            if (!scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https")) throw new ParseException(400, "invalid request target scheme");
            int authEnd = schemeEnd + 3;
            while (authEnd < target.length() && target.charAt(authEnd) != '/' && target.charAt(authEnd) != '?') authEnd++;
            String authority = target.substring(schemeEnd + 3, authEnd);
            if (authority.isEmpty() || authority.indexOf('@') >= 0) throw new ParseException(400, "invalid authority in request target");
            out.absoluteAuthority = authority;
            splitQuery((target.startsWith("/", authEnd) ? "" : "/") + target.substring(authEnd), out);
        }
    }

    /**
     * No URL has one there, and what reads the path next may take it for a slash. Browsers write a slash instead, but leave it as it
     * is in a query.
     */
    static boolean backslashInPath(String target) {
        int at = target.indexOf('\\');
        int query = target.indexOf('?');
        return at >= 0 && (query < 0 || at < query);
    }

    private static void splitQuery(String pathAndQuery, ParsedHead out) {
        int q = pathAndQuery.indexOf('?');
        if (q < 0) { out.rawPath = pathAndQuery; out.rawQuery = null; }
        else { out.rawPath = pathAndQuery.substring(0, q); out.rawQuery = pathAndQuery.substring(q + 1); }
    }

    /**
     * Index of the CR of the first CRLF in b[from..end). Throws if a bare LF is found, if a lone CR is followed by something
     * other than LF, or if the line already exceeds {@code limit} bytes. Returns -1 when more bytes are needed.
     */
    private static int findCrlf(byte[] b, int from, int end, int limit, int tooLongStatus, String tooLong) throws ParseException {
        for (int i = from; i < end; i++) {
            byte c = b[i];
            if (c == '\n') throw new ParseException(400, "bare LF");
            if (c == '\r') {
                if (i + 1 >= end) {
                    if (i - from > limit) throw new ParseException(tooLongStatus, tooLong);
                    return -1;
                }
                if (b[i + 1] != '\n') throw new ParseException(400, "bare CR");
                if (i - from > limit) throw new ParseException(tooLongStatus, tooLong);
                return i;
            }
            if (c == 0) throw new ParseException(400, "NUL byte");
            if (i - from > limit) throw new ParseException(tooLongStatus, tooLong);
        }
        return -1;
    }

    private static int indexOf(byte[] b, int from, int end, char c) {
        for (int i = from; i < end; i++) if (b[i] == c) return i;
        return -1;
    }

    private static String lowerAscii(byte[] b, int off, int len) {
        byte[] t = new byte[len];
        for (int i = 0; i < len; i++) { byte c = b[off + i]; t[i] = (c >= 'A' && c <= 'Z') ? (byte) (c + 32) : c; }
        return new String(t, StandardCharsets.ISO_8859_1);
    }
}
