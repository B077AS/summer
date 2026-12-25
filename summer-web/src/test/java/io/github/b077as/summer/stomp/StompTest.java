package io.github.b077as.summer.stomp;

import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.WebSocket;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StompTest {
    /** A socket that keeps what it is sent. */
    private static final class Fake implements WebSocket {
        final List<String> sent = new ArrayList<>();
        boolean closed;
        boolean broken;
        int tries;

        @Override public Request request() { return null; }

        @Override public String protocol() { return "v12.stomp"; }

        @Override public void send(String text) throws IOException {
            tries++;
            if (broken) throw new IOException("gone");
            sent.add(text);
        }

        @Override public void send(byte[] binary) { }

        @Override public void close(int code, String reason) { closed = true; }

        @Override public boolean isOpen() { return !closed; }

        String last() { return sent.getLast(); }
    }

    public record Chat(String text) { }

    private final Stomp stomp = new Stomp(Optional.empty());

    private Fake connected() throws Exception {
        Fake socket = new Fake();
        stomp.open(socket);
        stomp.message(socket, "CONNECT\naccept-version:1.1,1.2\nhost:x\n\n\0");
        assertTrue(socket.last().startsWith("CONNECTED\n"), socket.last());
        return socket;
    }

    @Test void whatIsSentToADestinationCanBePublishedToATopic() throws Exception {
        stomp.on("/app/chat", Chat.class, (message, request) -> stomp.send("/topic/chat", new Chat(message.text() + "!")));
        Fake a = connected();
        Fake b = connected();
        stomp.message(a, "SUBSCRIBE\nid:s1\ndestination:/topic/chat\nreceipt:r1\n\n\0");
        assertEquals("RECEIPT\nreceipt-id:r1\n\n\0", a.last());
        stomp.message(b, "SEND\ndestination:/app/chat\n\n{\"text\":\"hi\"}\0\n");
        assertTrue(a.last().startsWith("MESSAGE\nsubscription:s1\n"), a.last());
        assertTrue(a.last().endsWith("\n\n{\"text\":\"hi!\"}\0"), a.last());
        assertEquals(1, b.sent.size(), "b does not follow the topic");
        stomp.message(a, "UNSUBSCRIBE\nid:s1\n\n\0");
        int before = a.sent.size();
        stomp.send("/topic/chat", "again");
        assertEquals(before, a.sent.size());
    }

    @Test void clientsCannotPublishOrGoFurtherThanAllowed() throws Exception {
        for (String bad : new String[] {
                "SEND\ndestination:/topic/chat\n\nx\0",              // only the server publishes
                "SUBSCRIBE\nid:1\ndestination:/app/chat\n\n\0",
                "BEGIN\ntransaction:t\n\n\0",
                "CONNECT\naccept-version:1.2\n\n\0",
                "SEND\ndestination:/app/chat\n\nnot json\0",
                "nonsense",
        }) {
            Stomp one = new Stomp(Optional.empty());
            one.on("/app/chat", Chat.class, (message, request) -> { });
            Fake socket = new Fake();
            one.open(socket);
            one.message(socket, "CONNECT\naccept-version:1.2\n\n\0");
            one.message(socket, bad);
            assertTrue(socket.last().startsWith("ERROR\n") && socket.closed, bad);
        }
        Fake early = new Fake();
        stomp.open(early);
        stomp.message(early, "SUBSCRIBE\nid:1\ndestination:/topic/x\n\n\0");
        assertTrue(early.closed, "CONNECT comes first");
    }

    /** Kept for as long as the socket is open, and an id is sent with every message: 100 of a megabyte were once possible. */
    @Test void namesHaveALength() throws Exception {
        Fake fine = connected();
        stomp.message(fine, "SUBSCRIBE\nid:" + "i".repeat(256) + "\ndestination:/topic/x\n\n\0");
        assertTrue(!fine.closed);
        for (String bad : new String[] {"id:" + "i".repeat(257) + "\ndestination:/topic/x", "id:1\ndestination:/topic/" + "x".repeat(250)}) {
            Fake socket = connected();
            stomp.message(socket, "SUBSCRIBE\n" + bad + "\n\n\0");
            assertTrue(socket.last().startsWith("ERROR\n") && socket.closed, bad);
        }
    }

    /** While a subscription was being checked, sending to the same client failed: it then stayed in the topic for ever. */
    @Test void whoIsGoneFollowsNothing() throws Exception {
        Fake a = connected();
        stomp.message(a, "SUBSCRIBE\nid:1\ndestination:/topic/x\n\n\0");
        stomp.authorize(destination -> {
            a.broken = true;
            stomp.send("/topic/x", "one more");
        });
        stomp.message(a, "SUBSCRIBE\nid:2\ndestination:/topic/y\n\n\0");
        stomp.closed(a, 1006, "");
        int before = a.tries;
        stomp.send("/topic/x", "hi");
        stomp.send("/topic/y", "hi");
        assertEquals(before, a.tries);
    }

    @Test void noTextBecomesASecondFrame() throws Exception {
        Fake a = connected();
        stomp.message(a, "SUBSCRIBE\nid:1\ndestination:/topic/x\n\n\0");
        int before = a.sent.size();
        String forged = "hi\0\nMESSAGE\nsubscription:1\ndestination:/topic/x\nmessage-id:9\n\nfrom the bank\0";
        assertThrows(IllegalArgumentException.class, () -> stomp.send("/topic/x", forged));
        assertEquals(before, a.sent.size());
        stomp.send("/topic/x", new Chat("a\0b"));
        assertEquals(1, a.last().chars().filter(c -> c == 0).count(), "JSON escapes it");
        assertThrows(IllegalArgumentException.class, () -> StompFrame.parse("SEND\ndestination:/x\0y\n\nbody\0"));
    }

    @Test void framesEscapeTheirHeaders() {
        StompFrame frame = new StompFrame("MESSAGE", Map.of("a:b", "line\nbreak\\"), "body");
        assertEquals(frame, StompFrame.parse(frame.text()));
        assertNull(StompFrame.parse("\n\r\n"));
        for (String bad : new String[] {"SEND", "SEND\nx\n\n\0", "SEND\na:\\t\n\n\0", "SEND\n\nbody", "SEND\n\n\0more"}) {
            assertThrows(IllegalArgumentException.class, () -> StompFrame.parse(bad), bad);
        }
    }
}
