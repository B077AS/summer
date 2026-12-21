package io.github.b077as.summer.jackson;

import io.github.b077as.summer.web.BadRequest;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JacksonCodecTest {
    public record Item(String name, Optional<Integer> count, List<String> tags) { }

    private final JacksonCodec codec = new JacksonCodec(Optional.empty());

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

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
