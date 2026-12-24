package io.github.b077as.summer.web;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Turns values into JSON and back. json77 is the default; a component of this type replaces it. */
public interface JsonCodec {
    /** A JSON object that has been read, of which each part is turned into a value when it is asked for. */
    @FunctionalInterface
    interface Parts {
        /** The value under {@code key}, or null if it is missing or null. Throws {@link BadRequest} if it is no {@code type}. */
        Object read(String key, Type type);
    }

    byte[] write(Object value);

    /** Throws {@link BadRequest} if the text is not the JSON of a {@code type}. */
    Object read(byte[] json, Type type);

    /**
     * Reads an object whose parts say what the others are, as in {@code {"type": ..., "payload": ...}}. As strict as
     * {@link #read}. This default goes through a map and writes each part again; a codec with a tree of its own does better.
     */
    default Parts open(String json) {
        Map<?, ?> all = (Map<?, ?>) read(json.getBytes(StandardCharsets.UTF_8), Map.class);
        return (key, type) -> all.get(key) == null ? null : read(write(all.get(key)), type);
    }
}
