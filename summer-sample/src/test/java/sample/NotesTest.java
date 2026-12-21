package sample;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The whole application, on a real socket and a free port. */
class NotesTest {
    @Test void notesCanBeAddedListedAndRemoved() throws IOException {
        try (Container app = Summer.builder(new NotesAppWiring()).args("--server.port=0").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            expect(send(port, "POST /notes", "{\"text\":\"buy milk\"}"), "200", "\"id\":1", "\"text\":\"buy milk\"");
            expect(send(port, "GET /notes/1", ""), "200", "buy milk");
            expect(send(port, "GET /notes?search=bread", ""), "200", "[]");
            expect(send(port, "DELETE /notes/1", ""), "204");
            expect(send(port, "GET /notes/1", ""), "404", "application/problem+json");
        }
    }

    private static void expect(String response, String status, String... parts) {
        assertTrue(response.startsWith("HTTP/1.1 " + status), response);
        for (String part : parts) assertTrue(response.contains(part), response);
    }

    private static String send(int port, String line, String json) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write((line + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + json.length() + "\r\n\r\n" + json).getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
