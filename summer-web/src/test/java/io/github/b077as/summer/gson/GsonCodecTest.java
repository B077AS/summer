package io.github.b077as.summer.gson;

import com.google.gson.annotations.SerializedName;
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

    public record Inner(@SerializedName(value = "n", alternate = "number") Optional<Integer> count, Optional<Inner> next) { }

    public record Outer(String name, Inner inner, List<Inner> all) { }

    /** It was null, and a 500 in the route that asked for its value. */
    public record Order(int quantity, Optional<String> note) { }

    @Test void aNumberThatDoesNotFitARecordWithOptionalsIsRefused() {
        for (String quantity : List.of("4294967297", "1.5", "1e400")) {
            for (String note : List.of("", ",\"note\":\"x\"")) {
                String json = "{\"quantity\":" + quantity + note + "}";
                assertThrows(RuntimeException.class, () -> codec.read(bytes(json), Order.class), json);
            }
        }
        assertEquals(new Order(3, Optional.empty()), codec.read(bytes("{\"quantity\":3}"), Order.class));
    }

    @Test void anOptionalThatIsNotThereIsEmpty() {
        assertEquals(new Item("a", Optional.empty(), List.of()), codec.read(bytes("{\"name\":\"a\",\"tags\":[]}"), Item.class));
        assertEquals(new Item("a", Optional.empty(), null), codec.open("{\"payload\":{\"name\":\"a\"}}").read("payload", Item.class));
        Inner nothing = new Inner(Optional.empty(), Optional.empty());
        assertEquals(new Outer("a", nothing, List.of(nothing, new Inner(Optional.of(1), Optional.of(nothing)))),
                codec.read(bytes("{\"name\":\"a\",\"inner\":{},\"all\":[{},{\"n\":1,\"next\":{}}]}"), Outer.class));
        assertEquals(new Inner(Optional.of(2), Optional.empty()), codec.read(bytes("{\"number\":2}"), Inner.class));
        assertThrows(BadRequest.class, () -> codec.read(bytes("{\"n\":\"many\"}"), Inner.class));
        assertThrows(BadRequest.class, () -> codec.read(bytes("[]"), Inner.class));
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
