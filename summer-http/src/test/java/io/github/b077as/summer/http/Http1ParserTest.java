package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** The parser is the security perimeter: valid input must parse exactly, ambiguous or malformed input must be rejected, never repaired. */
class Http1ParserTest {
    static final ServerConfig CFG = ServerConfig.builder().maxRequestLine(200).maxHeaderBytes(600).maxHeaderCount(8).maxBodyBytes(1000).build();

    static ParsedHead parse(String raw) throws ParseException {
        byte[] b = raw.getBytes(StandardCharsets.ISO_8859_1);
        ParsedHead h = new ParsedHead();
        int n = Http1Parser.parseHead(b, 0, b.length, CFG, h);
        assertEquals(n, h.length);
        return n == 0 ? null : h;
    }

    static int statusOf(String raw) {
        try { parse(raw); } catch (ParseException e) { return e.status; }
        return 0;
    }

    // ------------------------------------------------------------------ valid

    @Test void simpleGet() throws Exception {
        ParsedHead h = parse("GET /users/7?x=1&y=2 HTTP/1.1\r\nHost: example.com\r\nAccept: */*\r\n\r\n");
        assertEquals(Method.GET, h.method);
        assertEquals("/users/7?x=1&y=2", h.target);
        assertEquals("/users/7", h.rawPath);
        assertEquals("x=1&y=2", h.rawQuery);
        assertFalse(h.http10);
        assertTrue(h.keepAlive);
        assertEquals("example.com", h.headers.first("host"));
        assertEquals("*/*", h.headers.first("ACCEPT"));
        assertEquals(-1, h.contentLength);
    }

    @Test void headerNamesAreLowerCasedAndValuesTrimmed() throws Exception {
        ParsedHead h = parse("GET / HTTP/1.1\r\nHOST:   a.b  \r\nX-Custom-Thing:\t v \t\r\n\r\n");
        assertEquals("host", h.headers.nameAt(0));
        assertEquals("a.b", h.headers.valueAt(0));
        assertEquals("v", h.headers.first("x-custom-thing"));
    }

    @Test void emptyHeaderValueIsAllowed() throws Exception {
        assertEquals("", parse("GET / HTTP/1.1\r\nHost: a\r\nX-Empty:\r\n\r\n").headers.first("x-empty"));
    }

    @Test void oneLeadingEmptyLineIsTolerated() throws Exception {
        assertEquals("/", parse("\r\nGET / HTTP/1.1\r\nHost: a\r\n\r\n").rawPath);
        assertEquals(400, statusOf("\r\n\r\nGET / HTTP/1.1\r\nHost: a\r\n\r\n"), "two empty lines are not tolerated");
    }

    @Test void absoluteFormMatchingHost() throws Exception {
        ParsedHead h = parse("GET http://example.com/a/b?q=1 HTTP/1.1\r\nHost: EXAMPLE.com\r\n\r\n");
        assertEquals("/a/b", h.rawPath);
        assertEquals("q=1", h.rawQuery);
    }

    @Test void absoluteFormWithoutPath() throws Exception {
        assertEquals("/", parse("GET http://example.com HTTP/1.1\r\nHost: example.com\r\n\r\n").rawPath);
    }

    @Test void absoluteFormWithAQueryButNoPath() throws Exception {
        ParsedHead h = parse("GET http://example.com?next=/a/b HTTP/1.1\r\nHost: example.com\r\n\r\n");
        assertEquals("/", h.rawPath);
        assertEquals("next=/a/b", h.rawQuery);
    }

    @Test void optionsAsterisk() throws Exception {
        assertEquals("*", parse("OPTIONS * HTTP/1.1\r\nHost: a\r\n\r\n").rawPath);
    }

    @Test void http10WithoutHost() throws Exception {
        ParsedHead h = parse("GET / HTTP/1.0\r\n\r\n");
        assertTrue(h.http10);
        assertFalse(h.keepAlive, "HTTP/1.0 closes unless it asks for keep-alive");
        assertTrue(parse("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n").keepAlive);
    }

    @Test void connectionClose() throws Exception {
        assertFalse(parse("GET / HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n").keepAlive);
        assertFalse(parse("GET / HTTP/1.1\r\nHost: a\r\nConnection: keep-alive, close\r\n\r\n").keepAlive);
    }

    @Test void closeWinsOverKeepAliveAcrossHeaders() throws Exception {
        assertFalse(parse("GET / HTTP/1.1\r\nHost: a\r\nConnection: close\r\nConnection: keep-alive\r\n\r\n").keepAlive);
        assertFalse(parse("GET / HTTP/1.1\r\nHost: a\r\nConnection: keep-alive\r\nConnection: close\r\n\r\n").keepAlive);
    }

    @Test void bodyFraming() throws Exception {
        assertEquals(5, parse("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 5\r\n\r\n").contentLength);
        assertEquals(0, parse("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 0\r\n\r\n").contentLength);
        assertTrue(parse("POST / HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: Chunked\r\n\r\n").chunked);
    }

    @Test void expectContinue() throws Exception {
        assertTrue(parse("POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 3\r\nExpect: 100-Continue\r\n\r\n").expectContinue);
    }

    @Test void headLengthExcludesFollowingBytes() throws Exception {
        String head = "POST / HTTP/1.1\r\nHost: a\r\nContent-Length: 3\r\n\r\n";
        byte[] b = (head + "abc").getBytes(StandardCharsets.ISO_8859_1);
        ParsedHead h = new ParsedHead();
        assertEquals(head.length(), Http1Parser.parseHead(b, 0, b.length, CFG, h));
    }

    /** Streaming reads: any proper prefix of a valid head must say "need more bytes", never throw, never succeed early. */
    @Test void everyProperPrefixAsksForMore() throws Exception {
        String raw = "POST /a/b?c=d HTTP/1.1\r\nHost: example.com\r\nContent-Length: 5\r\nX-A: b\r\n\r\n";
        for (int cut = 0; cut < raw.length(); cut++) {
            assertNull(parse(raw.substring(0, cut)), "prefix of length " + cut);
        }
        assertNotNull(parse(raw));
    }

    // ------------------------------------------------------------------ rejected (request smuggling and friends)

    @ParameterizedTest(name = "[{index}] {0} -> 400")
    @CsvSource(delimiter = '|', value = {
            "bare LF in request line      | GET / HTTP/1.1\\nHost: a\\r\\n\\r\\n",
            "bare LF in header            | GET / HTTP/1.1\\r\\nHost: a\\nX: y\\r\\n\\r\\n",
            "bare CR in header            | GET / HTTP/1.1\\r\\nHost: a\\rX: y\\r\\n\\r\\n",
            "obsolete line folding        | GET / HTTP/1.1\\r\\nHost: a\\r\\n folded\\r\\n\\r\\n",
            "tab line folding             | GET / HTTP/1.1\\r\\nHost: a\\r\\n\\tfolded\\r\\n\\r\\n",
            "space before colon           | GET / HTTP/1.1\\r\\nHost : a\\r\\n\\r\\n",
            "space inside header name     | GET / HTTP/1.1\\r\\nHo st: a\\r\\n\\r\\n",
            "empty header name            | GET / HTTP/1.1\\r\\nHost: a\\r\\n: x\\r\\n\\r\\n",
            "no colon                     | GET / HTTP/1.1\\r\\nHost: a\\r\\nnocolon\\r\\n\\r\\n",
            "NUL in value                 | GET / HTTP/1.1\\r\\nHost: a\\r\\nX: a\\u0000b\\r\\n\\r\\n",
            "control char in value        | GET / HTTP/1.1\\r\\nHost: a\\r\\nX: a\\u0001b\\r\\n\\r\\n",
            "DEL in value                 | GET / HTTP/1.1\\r\\nHost: a\\r\\nX: a\\u007fb\\r\\n\\r\\n",
            "missing Host (1.1)           | GET / HTTP/1.1\\r\\n\\r\\n",
            "duplicate Host               | GET / HTTP/1.1\\r\\nHost: a\\r\\nHost: a\\r\\n\\r\\n",
            "Host with userinfo           | GET / HTTP/1.1\\r\\nHost: u@a\\r\\n\\r\\n",
            "Host with path               | GET / HTTP/1.1\\r\\nHost: a/b\\r\\n\\r\\n",
            "Host with comma list         | GET / HTTP/1.1\\r\\nHost: a, b\\r\\n\\r\\n",
            "Host contradicts target      | GET http://a/ HTTP/1.1\\r\\nHost: b\\r\\n\\r\\n",
            "duplicate Content-Length     | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 5\\r\\nContent-Length: 5\\r\\n\\r\\n",
            "Content-Length list          | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 5, 5\\r\\n\\r\\n",
            "Content-Length letters       | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 5x\\r\\n\\r\\n",
            "Content-Length negative      | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: -1\\r\\n\\r\\n",
            "Content-Length plus sign     | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: +1\\r\\n\\r\\n",
            "Content-Length hex           | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 0x10\\r\\n\\r\\n",
            "Content-Length empty         | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length:\\r\\n\\r\\n",
            "Content-Length overflow      | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 99999999999999999999\\r\\n\\r\\n",
            "CL and TE together (CL.TE)   | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 4\\r\\nTransfer-Encoding: chunked\\r\\n\\r\\n",
            "TE and CL together (TE.CL)   | POST / HTTP/1.1\\r\\nHost: a\\r\\nTransfer-Encoding: chunked\\r\\nContent-Length: 4\\r\\n\\r\\n",
            "duplicate TE                 | POST / HTTP/1.1\\r\\nHost: a\\r\\nTransfer-Encoding: chunked\\r\\nTransfer-Encoding: chunked\\r\\n\\r\\n",
            "TE in HTTP/1.0               | POST / HTTP/1.0\\r\\nTransfer-Encoding: chunked\\r\\n\\r\\n",
            "Content-Length leading zeros     | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 007\\r\\n\\r\\n",
            "double space in request line | GET  / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "tab in request line          | GET\\t/ HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "no target                    | GET HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "target without slash         | GET foo HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "fragment in target           | GET /a#b HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "backslash in the path        | GET /\\..env HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "backslash, absolute target   | GET http://a\\b/ HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "control char in target       | GET /a\\u0001b HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "raw non-ASCII in target      | GET /\\u00e9 HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "asterisk for GET             | GET * HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "userinfo in absolute target  | GET http://u@a/ HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "ftp absolute target          | GET ftp://a/ HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "lowercase version            | GET / http/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "version with junk            | GET / HTTP/1.1x\\r\\nHost: a\\r\\n\\r\\n",
            "version without minor        | GET / HTTP/1\\r\\nHost: a\\r\\n\\r\\n",
            "HTTP/0.9 style               | GET /\\r\\nHost: a\\r\\n\\r\\n",
            "empty method                 |  / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "method with bad char         | G(T / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "two leading empty lines      | \\r\\n\\r\\nGET / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
    })
    void rejectedWith400(String why, String escaped) {
        assertEquals(400, statusOf(unescape(escaped)), why);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @CsvSource(delimiter = '|', value = {
            "501 | unknown method        | FOO / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "501 | CONNECT               | CONNECT a:443 HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "501 | TRACE                 | TRACE / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "501 | lowercase method      | get / HTTP/1.1\\r\\nHost: a\\r\\n\\r\\n",
            "501 | TE gzip               | POST / HTTP/1.1\\r\\nHost: a\\r\\nTransfer-Encoding: gzip\\r\\n\\r\\n",
            "501 | TE gzip then chunked  | POST / HTTP/1.1\\r\\nHost: a\\r\\nTransfer-Encoding: gzip, chunked\\r\\n\\r\\n",
            "505 | HTTP/2.0 line         | GET / HTTP/2.0\\r\\nHost: a\\r\\n\\r\\n",
            "505 | HTTP/1.2              | GET / HTTP/1.2\\r\\nHost: a\\r\\n\\r\\n",
            "505 | HTTP/0.9              | GET / HTTP/0.9\\r\\nHost: a\\r\\n\\r\\n",
            "417 | unknown Expect        | POST / HTTP/1.1\\r\\nHost: a\\r\\nExpect: magic\\r\\n\\r\\n",
            "413 | Content-Length > max  | POST / HTTP/1.1\\r\\nHost: a\\r\\nContent-Length: 1001\\r\\n\\r\\n",
    })
    void rejectedWithSpecificStatus(int status, String why, String escaped) {
        assertEquals(status, statusOf(unescape(escaped)), why);
    }

    @ParameterizedTest(name = "[{index}] Host: {0}")
    @CsvSource(delimiter = '|', value = {"example.com", "EXAMPLE.com", "example.com:8080", "localhost", "127.0.0.1:80", "a-b.c_d", "xn--bcher-kva.example",
            "%41.com", "[::1]", "[::1]:8080", "[2001:db8::1]:443", "a:65535"})
    void validHosts(String host) throws Exception {
        assertNotNull(parse("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n"), host);
    }

    @ParameterizedTest(name = "[{index}] Host: {0}")
    @CsvSource(delimiter = '|', value = {"exam`le.com", "exa\"mple", "ex}mple.com", "example.com:", ":example.com", "example.com:port", "example.com:123456", "example.com:65536",
            "a:1:2", "::1", "[::1", "[]", "[g::1]", "a%zz.com", "a%4", "a%", "a;b", "a=b", "a!b", "a(b)", "a*b", "a+b", "a'b", "a$b", "a&b", "a{b}", "a[b]", "a<b>", "a^b"})
    void invalidHosts(String host) {
        assertEquals(400, statusOf("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n"), host);
    }

    /** Browsers leave it as it is there. */
    @Test void aBackslashInTheQueryIsFine() throws Exception {
        assertEquals("q=a\\b", parse("GET /x?q=a\\b HTTP/1.1\r\nHost: a\r\n\r\n").rawQuery);
    }

    @Test void pipeInHostIsRejected() { assertEquals(400, statusOf("GET / HTTP/1.1\r\nHost: a|b\r\n\r\n")); }

    @Test void nonAsciiHostIsRejected() {
        assertEquals(400, statusOf("GET / HTTP/1.1\r\nHost: b\u00fccher.example\r\n\r\n"));
    }

    @Test void limits() {
        assertEquals(414, statusOf("GET /" + "a".repeat(300) + " HTTP/1.1\r\nHost: a\r\n\r\n"), "request line over the limit");
        StringBuilder many = new StringBuilder("GET / HTTP/1.1\r\nHost: a\r\n");
        for (int i = 0; i < 9; i++) many.append("X-").append(i).append(": v\r\n");
        assertEquals(431, statusOf(many + "\r\n"), "more than maxHeaderCount fields");
        assertEquals(431, statusOf("GET / HTTP/1.1\r\nHost: a\r\nX-Big: " + "v".repeat(700) + "\r\n\r\n"), "header section over maxHeaderBytes");
    }

    @Test void oversizedPartialLineIsRejectedBeforeItEnds() {
        // no CRLF yet, but already longer than the request-line limit: do not wait for more bytes
        assertEquals(414, statusOf("GET /" + "a".repeat(300)));
    }

    @Test void atTheLimitIsFine() throws Exception {
        String line = "GET /" + "a".repeat(200 - "GET / HTTP/1.1".length()) + " HTTP/1.1";
        assertEquals(200, line.length());
        assertNotNull(parse(line + "\r\nHost: a\r\n\r\n"));
    }

    private static String unescape(String s) {
        return s.replace("\\r", "\r").replace("\\n", "\n").replace("\\t", "\t")
                .replace("\\u0000", "\u0000").replace("\\u0001", "\u0001").replace("\\u007f", "\u007f").replace("\\u00e9", "\u00e9");
    }
}
