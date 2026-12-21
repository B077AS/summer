package io.github.b077as.summer.web;

import java.lang.reflect.Type;

/** Turns values into JSON and back. json77 is the default; a component of this type replaces it. */
public interface JsonCodec {
    byte[] write(Object value);

    /** Throws {@link BadRequest} if the text is not the JSON of a {@code type}. */
    Object read(byte[] json, Type type);
}
