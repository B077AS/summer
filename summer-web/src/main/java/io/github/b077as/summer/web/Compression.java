package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Exchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/**
 * Gzip for buffered text responses, off unless {@code web.compression.enabled}: compressing a page that mixes a secret
 * with text the client chose lets the size leak the secret (BREACH), so it is the application's decision.
 */
final class Compression {
    private Compression() { }

    static void apply(WebOptions options, Exchange exchange) {
        var response = exchange.response();
        int status = response.status();
        byte[] body = response.body();
        if (body.length == 0 || body.length < options.compressionMinSize() || status == 204 || status == 206 || status == 304) return;
        if (response.headers().contains("Content-Encoding") || !textual(response.headers().first("Content-Type"))) return;
        response.header("Vary", "Accept-Encoding");
        if (!accepts(exchange.request().headers().first("Accept-Encoding"))) return;
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.length / 2);
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        response.setHeader("Content-Encoding", "gzip");
        response.body(out.toByteArray());
    }

    private static boolean textual(String type) {
        if (type == null) return false;
        String media = type.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
        return media.startsWith("text/") && !media.equals("text/event-stream") || media.endsWith("+json") || media.endsWith("+xml")
                || media.equals("application/json") || media.equals("application/javascript") || media.equals("application/xml");
    }

    private static boolean accepts(String header) {
        return header != null && Accept.quality(header, "gzip") > 0;
    }
}
