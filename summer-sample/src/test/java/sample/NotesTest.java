package sample;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The whole application, on a real socket and a free port. */
class NotesTest {
    @Test void notesAreStoredAndListedUpToTheLimit() throws IOException {
        try (Container app = Summer.builder(new NotesAppWiring()).args("--server.port=0", "--notes.limit=2").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            assertEquals("note 1", send(port, "POST /notes", "first"));
            send(port, "POST /notes", "second");
            send(port, "POST /notes", "third");
            assertEquals("2. second\n3. third", send(port, "GET /notes", ""));
        }
    }

    private static String send(int port, String line, String body) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write((line + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Length: "
                    + body.length() + "\r\n\r\n" + body).getBytes(StandardCharsets.US_ASCII));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return response.substring(response.indexOf("\r\n\r\n") + 4);
        }
    }
}
