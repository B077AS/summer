package io.github.b077as.summer.web;

import com.google.gson.Gson;
import io.github.b077as.json.Json77;
import io.github.b077as.summer.gson.GsonCodec;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.http.WebSocket;
import io.github.b077as.summer.jackson.JacksonCodec;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonSocketTest {
    public record Member(String name) { }

    public record Say(String text, int times) { }

    /** A socket that keeps what it is sent. */
    private static final class Fake implements WebSocket {
        final List<String> sent = new ArrayList<>();
        int code;
        boolean broken;

        @Override public Request request() { return null; }

        @Override public String protocol() { return null; }

        @Override public void send(String text) throws IOException {
            if (broken) throw new IOException("gone");
            sent.add(text);
        }

        @Override public void send(byte[] binary) { }

        @Override public void close(int code, String reason) { if (this.code == 0) this.code = code; }

        @Override public boolean isOpen() { return code == 0; }
    }

    private static class Room extends JsonSocket<Member> {
        Member next = new Member("ann");
        RuntimeException fails;
        final List<Member> gone = new ArrayList<>();

        @Override protected Member connected(WebSocket socket) {
            if (fails != null) throw fails;
            return next;
        }

        @Override protected void disconnected(Member who) { gone.add(who); }
    }

    private static final JsonCodec JSON77 = new Json77Codec(Json77.builder().build());

    /** A codec an application wrote before there was {@code open}. */
    private static final JsonCodec PLAIN = new JsonCodec() {
        @Override public byte[] write(Object value) { return JSON77.write(value); }

        @Override public Object read(byte[] json, Type type) { return JSON77.read(json, type); }
    };

    private static Map<String, JsonCodec> codecs() {
        Map<String, JsonCodec> all = new LinkedHashMap<>();
        all.put("json77", JSON77);
        all.put("gson", new GsonCodec(Optional.empty()));
        all.put("own gson", new GsonCodec(Optional.of(new Gson())));
        all.put("jackson", new JacksonCodec(Optional.empty()));
        all.put("default", PLAIN);
        return all;
    }

    private final Room room = new Room();

    private Fake join(String name) throws Exception {
        room.codec(JSON77);
        room.next = name == null ? null : new Member(name);
        Fake socket = new Fake();
        room.open(socket);
        return socket;
    }

    @Test void aMessageReachesItsReceiverWhateverTheOrderOfItsParts() throws Exception {
        for (var codec : codecs().entrySet()) {
            Room one = new Room();
            one.codec(codec.getValue());
            one.on("SAY", (payload, from, socket) -> {
                Say say = payload.as(Say.class);
                one.send(m -> true, "SAID", new Say(from.name() + ": " + say.text(), say.times() + 1));
            });
            Fake socket = new Fake();
            one.open(socket);
            one.message(socket, "{\"type\":\"SAY\",\"payload\":{\"text\":\"hi\",\"times\":1}}");
            one.message(socket, "{\"extra\":[1,{}],\"payload\":{\"times\":2,\"text\":\"caff\u00e8 \\uD83D\\uDE00\"},\"type\":\"SAY\"}");
            assertEquals(List.of("{\"type\":\"SAID\",\"payload\":{\"text\":\"ann: hi\",\"times\":2}}",
                    "{\"type\":\"SAID\",\"payload\":{\"text\":\"ann: caff\u00e8 \uD83D\uDE00\",\"times\":3}}"), socket.sent, codec.getKey());
        }
    }

    @Test void hostileJsonIsRefusedByEveryCodecAndTheSocketStaysOpen() throws Exception {
        String deep = "[".repeat(100_000);
        Map<String, String> all = new LinkedHashMap<>();
        for (String bad : List.of("", " ", "null", "[]", "1", "\"SAY\"", "{", "{\"type\":\"SAY\"", "{\"type\":\"SAY\"} x", "{type:\"SAY\"}",
                "{\"type\":\"SAY\",}", "{\"type\":\"SAY\",\"type\":\"OTHER\"}", "{\"type\":\"OTHER\",\"\\u0074ype\":\"SAY\"}",
                "{\"type\":\"SAY\",\"payload\":{\"text\":\"a\",\"text\":\"b\"}}", "{\"type\":\"SAY\",\"payload\":" + deep,
                "{\"type\":\"SAY\",\"payload\":" + deep + "]".repeat(100_000) + "}",
                "{}", "{\"type\":null}", "{\"type\":{}}", "{\"type\":[\"SAY\"]}", "{\"payload\":{}}")) all.put(bad, "\"status\":400");
        for (String unknown : List.of("say", "SAY ", "", "ERROR", "constructor", "SECRET-TEXT")) all.put("{\"type\":\"" + unknown + "\"}", "\"status\":404");
        for (var codec : codecs().entrySet()) {
            Room one = new Room();
            one.codec(codec.getValue());
            List<String> called = new ArrayList<>();
            one.on("SAY", (payload, from, socket) -> called.add("SAY"));
            one.on("OTHER", (payload, from, socket) -> called.add("OTHER"));
            Fake socket = new Fake();
            one.open(socket);
            for (var each : all.entrySet()) {
                String shown = codec.getKey() + ": " + each.getKey().substring(0, Math.min(80, each.getKey().length()));
                socket.sent.clear();
                one.message(socket, each.getKey());
                assertEquals(1, socket.sent.size(), shown);
                String answer = socket.sent.getFirst();
                assertTrue(answer.startsWith("{\"type\":\"ERROR\",\"payload\":{") && answer.contains(each.getValue()), shown + " -> " + answer);
                assertFalse(answer.contains("\"of\"") || answer.contains("SECRET"), "the client's text is not sent back: " + answer);
                assertTrue(socket.isOpen(), shown);
            }
            assertEquals(List.of(), called, codec.getKey());
        }
    }

    @Test void aPayloadIsReadStrictlyAndOnlyWhenAskedFor() throws Exception {
        for (var codec : codecs().entrySet()) {
            Room one = new Room();
            one.codec(codec.getValue());
            one.on("SAY", (payload, from, socket) -> payload.as(Say.class));
            one.on("PING", (payload, from, socket) -> one.send(socket, "PONG", null));
            Fake socket = new Fake();
            one.open(socket);
            for (String bad : List.of("", ",\"payload\":null", ",\"payload\":[]", ",\"payload\":\"x\"", ",\"payload\":{\"times\":\"many\"}")) {
                socket.sent.clear();
                one.message(socket, "{\"type\":\"SAY\"" + bad + "}");
                String answer = String.join("", socket.sent);
                assertTrue(answer.contains("\"of\":\"SAY\",\"status\":400"), codec.getKey() + bad + " -> " + answer);
            }
            socket.sent.clear();
            one.message(socket, "{\"type\":\"PING\",\"payload\":{\"times\":\"many\"}}");
            assertEquals(List.of("{\"type\":\"PONG\"}"), socket.sent, codec.getKey());
        }
    }

    @Test void whatAMethodThrowsBecomesTheAnswer() throws Exception {
        room.on("GONE", (payload, from, socket) -> { throw new Conflict("already gone"); });
        room.on("SLOW", (payload, from, socket) -> {
            throw new HttpError(Status.TOO_MANY_REQUESTS, "slow down") {
                private static final long serialVersionUID = 1L;

                @Override public Map<String, String> headers() { return Map.of("Retry-After", "7"); }
            };
        });
        room.on("BAD", (payload, from, socket) -> Check.valid("x", (value, check) -> check.length("text", value, 2, 5)));
        room.on("BUG", (payload, from, socket) -> { throw new IllegalArgumentException("internal"); });
        Fake socket = join("ann");
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("GONE", "{\"of\":\"GONE\",\"status\":409,\"detail\":\"already gone\"}");
        expected.put("SLOW", "{\"of\":\"SLOW\",\"status\":429,\"detail\":\"slow down\",\"retryAfter\":7}");
        expected.put("BAD", "{\"of\":\"BAD\",\"status\":400,\"detail\":\"validation failed\",\"errors\":[{\"field\":\"text\",\"message\":\"at least 2 characters\"}]}");
        expected.put("BUG", "{\"of\":\"BUG\",\"status\":500,\"detail\":\"the message could not be handled\"}");
        List<String> logged = logging(() -> expected.keySet().forEach(type -> room.message(socket, "{\"type\":\"" + type + "\",\"payload\":\"PRIVATE\"}")));
        assertEquals(expected.values().stream().map(p -> "{\"type\":\"ERROR\",\"payload\":" + p + "}").toList(), socket.sent);
        assertTrue(logged.stream().anyMatch(l -> l.contains("@Receive(\"BUG\") failed")), logged.toString());
        assertTrue(logged.stream().noneMatch(l -> l.contains("PRIVATE")), logged.toString());
    }

    @Test void nothingAClientSendsIsLogged() throws Exception {
        Fake socket = join("ann");
        List<String> logged = logging(() -> {
            for (String text : List.of("{\"type\":\"PRIVATE\"}", "PRIVATE", "{\"type\":\"PRIVATE", "{\"PRIVATE\":1}")) room.message(socket, text);
        });
        assertEquals(4, logged.size(), logged.toString());
        assertTrue(logged.stream().noneMatch(l -> l.contains("PRIVATE")), logged.toString());
        assertEquals(4, socket.sent.stream().filter(s -> !s.contains("PRIVATE")).count());
    }

    private static List<String> logging(Runnable work) {
        List<String> out = new ArrayList<>();
        Logger logger = Logger.getLogger("io.github.b077as.summer.web");
        Handler handler = new Handler() {
            @Override public void publish(LogRecord r) {
                out.add(r.getMessage() + " " + Arrays.toString(r.getParameters()) + " " + r.getThrown());
            }

            @Override public void flush() { }

            @Override public void close() { }
        };
        Level before = logger.getLevel();
        logger.setLevel(Level.ALL);
        handler.setLevel(Level.ALL);
        logger.addHandler(handler);
        try {
            work.run();
        } finally {
            logger.removeHandler(handler);
            logger.setLevel(before);
        }
        return out;
    }

    @Test void sendingFindsEveryConnectionThatMatches() throws Exception {
        Fake tab = join("ann");
        Fake other = join("ann");
        Fake bob = join("bob");
        room.send(m -> m.name().equals("ann"), "HI", null);
        assertEquals(List.of(1, 1, 0), List.of(tab.sent.size(), other.sent.size(), bob.sent.size()), "two equal records are two connections");
        tab.broken = true;
        room.send(m -> true, "HI", null);
        assertEquals(List.of(1, 2, 1), List.of(tab.sent.size(), other.sent.size(), bob.sent.size()), "one that is gone stops nobody");
        room.close(m -> m.name().equals("ann"), 4000, "elsewhere");
        assertEquals(List.of(4000, 4000, 0), List.of(tab.code, other.code, bob.code));
        assertEquals(List.of(new Member("bob")), room.connections());
    }

    @Test void onlyWhoWasLetInLeaves() throws Exception {
        room.on("SAY", (payload, from, socket) -> room.send(m -> true, "SAID", null));
        Fake refused = join(null);
        assertEquals(1008, refused.code);
        room.message(refused, "{\"type\":\"SAY\"}");
        room.closed(refused, 1008, "");
        room.fails = new Forbidden("no");
        assertEquals(1008, join("ann").code);
        room.fails = new IllegalStateException("bug");
        Fake broken = new Fake();
        assertThrows(IllegalStateException.class, () -> room.open(broken));   // the engine logs it and closes with 1011
        room.closed(broken, 1011, "");
        room.fails = null;
        assertEquals(List.of(), room.gone);
        assertEquals(List.of(), room.connections());
        assertEquals(List.of(), refused.sent);

        Fake ann = join("ann");
        room.closed(ann, 1006, "");
        room.closed(ann, 1006, "");
        assertEquals(List.of(new Member("ann")), room.gone);
        room.message(ann, "{\"type\":\"SAY\"}");
        assertEquals(List.of(), ann.sent);
    }

    @Test void binaryClosesAndATypeHasOneReceiver() throws Exception {
        Fake ann = join("ann");
        room.message(ann, new byte[] {1});
        assertEquals(1003, ann.code);
        room.on("SAY", (payload, from, socket) -> { });
        assertThrows(IllegalStateException.class, () -> room.on("SAY", (payload, from, socket) -> { }));
    }

    @Test void partsAreNullWhenMissing() {
        for (var codec : codecs().entrySet()) {
            JsonCodec.Parts parts = codec.getValue().open("{\"a\":null,\"b\":\"x\",\"c\":9007199254740993}");
            assertNull(parts.read("a", String.class), codec.getKey());
            assertNull(parts.read("z", String.class), codec.getKey());
            assertEquals("x", parts.read("b", String.class), codec.getKey());
            assertEquals(9007199254740993L, parts.read("c", Long.class), codec.getKey());
        }
    }
}
