package io.github.b077as.summer.http;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpRequestDecoder;
import org.eclipse.jetty.http.HttpCompliance;
import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpParser;
import org.eclipse.jetty.http.HttpVersion;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** One adapter per parser: bytes in, "which requests did you see, and how did you stop" out. */
final class Adapters {
    private Adapters() {}

    /** accepted: "METHOD path" per request the parser delivered, in order. end: how it stopped. */
    record Verdict(List<String> accepted, String end) {
        boolean rejectedFirst() { return accepted.isEmpty() && end.startsWith("reject"); }
    }

    interface Parser {
        String name();
        Verdict run(byte[] input) throws Exception;
    }

    private static String normalize(String method, String target) {
        if (target.startsWith("http://") || target.startsWith("https://")) {          // absolute-form: compare the path, as Summer reports it
            int slash = target.indexOf('/', target.indexOf("://") + 3);
            target = slash < 0 ? "/" : target.substring(slash);
        }
        int q = target.indexOf('?');
        return method + " " + (q < 0 ? target : target.substring(0, q));
    }

    // ------------------------------------------------------------------ Summer: the real RequestAssembler, in memory

    /**
     * Summer's actual request assembler (parser, chunked decoder, framing) fed with plain byte arrays: no sockets, so no ephemeral-port
     * limits and no timing. {@code fragment} = 0 feeds everything at once, n > 0 feeds n bytes at a time (the verdict must not change).
     */
    static final class Summer implements Parser {
        private final int fragment;
        Summer(int fragment) { this.fragment = fragment; }
        public String name() { return fragment == 0 ? "summer" : "summer-frag" + fragment; }

        public Verdict run(byte[] input) {
            List<String> accepted = new ArrayList<>();
            String[] end = {"eof"};
            ServerConfig cfg = ServerConfig.builder().maxPipeline(1024).build();
            RequestAssembler.Sink sink = new RequestAssembler.Sink() {
                public void request(Request r, boolean closeAfter) {
                    accepted.add(r.method() + " " + r.rawPath());
                    if (closeAfter) end[0] = "closed";
                }
                public void rejected(ParseException e) { end[0] = "reject:" + e.status; }
                public void sendContinue() { }
                public void overflow() { end[0] = "overflow"; }
            };
            RequestAssembler a = new RequestAssembler(cfg, sink, () -> null, null);
            if (fragment == 0) a.onData(input, 0, input.length);
            else for (int pos = 0; pos < input.length; pos += fragment) a.onData(input, pos, Math.min(input.length, pos + fragment));
            return new Verdict(accepted, end[0]);
        }
    }

    // ------------------------------------------------------------------ Netty

    static final class Netty implements Parser {
        public String name() { return "netty"; }
        public Verdict run(byte[] input) {
            EmbeddedChannel ch = new EmbeddedChannel(new HttpRequestDecoder());
            List<String> accepted = new ArrayList<>();
            String end = "eof";
            try {
                ch.writeInbound(Unpooled.wrappedBuffer(input));
                Object msg;
                while ((msg = ch.readInbound()) != null) {
                    if (msg instanceof HttpRequest r) {
                        if (r.decoderResult().isFailure()) { end = "reject"; break; }
                        accepted.add(normalize(r.method().name(), r.uri()));
                    } else if (msg instanceof io.netty.handler.codec.http.HttpContent c && c.decoderResult().isFailure()) { end = "reject"; break; }
                    io.netty.util.ReferenceCountUtil.release(msg);
                }
            } catch (RuntimeException e) {
                end = "reject";
            } finally { ch.finishAndReleaseAll(); }
            return new Verdict(accepted, end);
        }
    }

    // ------------------------------------------------------------------ Jetty

    static final class Jetty implements Parser {
        private final HttpCompliance compliance;
        private final String name;
        Jetty(String name, HttpCompliance compliance) { this.name = name; this.compliance = compliance; }
        public String name() { return name; }

        public Verdict run(byte[] input) {
            List<String> accepted = new ArrayList<>();
            boolean[] bad = {false};
            String[] pending = {null};
            HttpParser.RequestHandler h = new HttpParser.RequestHandler() {
                public void startRequest(String method, String uri, HttpVersion version) { pending[0] = normalize(method, uri); }
                public boolean content(ByteBuffer item) { return false; }
                public boolean headerComplete() { return false; }
                public boolean contentComplete() { return false; }
                public boolean messageComplete() { if (pending[0] != null) accepted.add(pending[0]); pending[0] = null; return true; }   // true = pause so we can reset
                public void parsedHeader(HttpField field) { }
                public void earlyEOF() { }
                public void badMessage(HttpException failure) { bad[0] = true; }
            };
            HttpParser p = new HttpParser(h, compliance);
            ByteBuffer buf = ByteBuffer.wrap(input);
            int guard = 0;
            while (buf.hasRemaining() && !bad[0] && guard++ < 1000) {
                int before = buf.remaining();
                boolean paused = p.parseNext(buf);
                if (bad[0]) break;
                if (p.isState(HttpParser.State.END) || p.isState(HttpParser.State.CLOSE) || p.isState(HttpParser.State.CLOSED)) {
                    if (p.isState(HttpParser.State.END)) { p.reset(); continue; }
                    break;
                }
                if (!paused && buf.remaining() == before) break;
            }
            return new Verdict(accepted, bad[0] ? "reject" : "eof");
        }
    }
}
