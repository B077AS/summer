package io.github.b077as.summer.web;

import io.github.b077as.summer.http.HttpServer;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.ServerConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What in-process tests cannot see: the framing of file, range, not-modified and HEAD answers on one connection. */
class OverTheWireTest {
    @TempDir Path dir;

    @Test void staticAnswersAreFramedSoThatTheConnectionCanBeReused() throws Exception {
        Files.writeString(dir.resolve("a.txt"), "0123456789");
        Router router = new Router(Optional.empty(), Optional.empty(), List.of(), List.of(), Optional.empty(), Map.of(), Map.of("static.dir", dir.toString()));
        router.add(Method.GET, "/hello", call -> call.text("hello"));
        try (HttpServer server = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).build(), router);
             Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5_000);
            String tag = exchange(socket, "GET /a.txt", "", "HTTP/1.1 200", "0123456789").split("etag: |ETag: ")[1].split("\r\n")[0];
            exchange(socket, "HEAD /a.txt", "", "HTTP/1.1 200", "\r\n\r\n");
            exchange(socket, "GET /a.txt", "If-None-Match: " + tag + "\r\n", "HTTP/1.1 304", "\r\n\r\n");
            exchange(socket, "GET /a.txt", "Range: bytes=2-4\r\n", "HTTP/1.1 206", "\r\n\r\n234");
            exchange(socket, "GET /hello", "", "HTTP/1.1 200", "\r\n\r\nhello");
        }
    }

    /** Sends one request and reads until the expected ending; a leftover byte would break the next status line. */
    private static String exchange(Socket socket, String line, String headers, String status, String ending) throws IOException {
        socket.getOutputStream().write((line + " HTTP/1.1\r\nHost: x\r\n" + headers + "\r\n").getBytes(StandardCharsets.US_ASCII));
        StringBuilder in = new StringBuilder();
        byte[] buffer = new byte[1024];
        while (!in.toString().endsWith(ending)) {
            int read = socket.getInputStream().read(buffer);
            assertTrue(read > 0, "closed after: " + in);
            in.append(new String(buffer, 0, read, StandardCharsets.ISO_8859_1));
        }
        assertEquals(status, in.substring(0, status.length()), in.toString());
        return in.toString();
    }
}
