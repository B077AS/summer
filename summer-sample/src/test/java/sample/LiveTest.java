package sample;

import io.github.b077as.summer.starter.WebServer;
import io.github.b077as.summer.test.SummerTest;
import io.github.b077as.summer.test.TestClient;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The event stream and the chat, read byte by byte from a plain socket. */
@SummerTest(value = NotesApp.class, server = true)
class LiveTest {
    private static Socket connect(WebServer server, String request) throws IOException {
        Socket socket = new Socket("127.0.0.1", server.port().orElseThrow());
        socket.setSoTimeout(5_000);
        socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
        return socket;
    }

    private static void awaitLine(BufferedReader in, String wanted) throws IOException {
        for (String line = in.readLine(); !wanted.equals(line); line = in.readLine()) {
            if (line == null) throw new IOException("the connection ended before " + wanted);
        }
    }

    @Test
    void aNewNoteReachesTheFeed(WebServer server, TestClient client) throws IOException {
        try (Socket socket = connect(server, "GET /feed HTTP/1.1\r\nHost: t\r\n\r\n")) {
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            awaitLine(in, ": following");
            client.post("/notes").json("{\"text\":\"buy milk\"}").send().expect(200);
            awaitLine(in, "data: buy milk");
        }
    }

    @Test
    void theChatRepeatsToEverybody(WebServer server) throws IOException {
        try (Socket socket = connect(server, "GET /chat HTTP/1.1\r\nHost: t\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")) {
            var in = socket.getInputStream();
            for (int ends = 0; ends < 4; ) {          // skip to the blank line that ends the handshake
                int b = in.read();
                ends = b == "\r\n\r\n".charAt(ends) ? ends + 1 : 0;
            }
            say(socket, "{\"type\":\"SAY\",\"payload\":{\"text\":\"hi\"}}");
            assertEquals("{\"type\":\"SAID\",\"payload\":{\"text\":\"hi\"}}", heard(socket));
            say(socket, "{\"type\":\"SAY\",\"payload\":{\"text\":\"\"}}");
            assertTrue(heard(socket).contains("at least 1 characters"));
        }
    }

    /** A short text frame, masked with zeros. */
    private static void say(Socket socket, String text) throws IOException {
        var frame = new ByteArrayOutputStream();
        frame.writeBytes(new byte[] {(byte) 0x81, (byte) (0x80 | text.length()), 0, 0, 0, 0});
        frame.writeBytes(text.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().write(frame.toByteArray());
    }

    private static String heard(Socket socket) throws IOException {
        var in = new DataInputStream(socket.getInputStream());
        assertEquals(0x81, in.readUnsignedByte());
        int length = in.readUnsignedByte();
        return new String(in.readNBytes(length == 126 ? in.readUnsignedShort() : length), StandardCharsets.UTF_8);
    }
}
