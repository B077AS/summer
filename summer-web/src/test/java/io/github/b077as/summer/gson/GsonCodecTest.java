package io.github.b077as.summer.gson;

import io.github.b077as.summer.web.BadRequest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GsonCodecTest {
    public record Item(String name, Optional<Integer> count, List<String> tags) { }

    private final GsonCodec codec = new GsonCodec(Optional.empty());

    @Test void recordsWithOptionalsSurviveARoundTrip() {
        Item item = new Item("a", Optional.of(2), List.of("x"));
        assertEquals(item, codec.read(codec.write(item), Item.class));
        assertEquals(Optional.empty(), ((Item) codec.read(bytes("{\"name\":\"a\",\"count\":null}"), Item.class)).count());
    }

    @Test void brokenInputIsABadRequest() {
        for (String broken : new String[] {"", "null", "{", "{}x", "{} {}", "{'name':'a'}", "{\"name\":\"a\",}",
                "{\"name\":\"a\",\"name\":\"b\"}", "{\"count\":\"many\"}"}) {
            assertThrows(BadRequest.class, () -> codec.read(bytes(broken), Item.class), broken);
        }
        assertThrows(BadRequest.class, () -> codec.read(new byte[] {'"', (byte) 0xff, '"'}, String.class));
    }

    public record Login(String password) {
        public Login {
            if (password.length() < 12) throw new IllegalArgumentException("too short");
        }
    }

    /** It was a 500, with what the client had sent in the log. */
    @Test void aValueARecordRefusesIsABadRequest() {
        assertThrows(BadRequest.class, () -> codec.read(bytes("{\"password\":\"hunter2\"}"), Login.class));
        assertThrows(BadRequest.class, () -> codec.open("{\"payload\":{\"password\":\"hunter2\"}}").read("payload", Login.class));
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
