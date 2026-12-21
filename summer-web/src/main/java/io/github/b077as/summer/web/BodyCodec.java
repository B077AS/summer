package io.github.b077as.summer.web;

import java.lang.reflect.Type;

/**
 * A second body format next to JSON. A component of this type reads request bodies of its media type, and answers
 * requests whose {@code Accept} prefers it to JSON. Errors stay problem+json.
 */
public interface BodyCodec {
    /** For example {@code application/xml}, without parameters. */
    String mediaType();

    byte[] write(Object value);

    /** Throws {@link BadRequest} if the bytes are not a {@code type}. */
    Object read(byte[] body, Type type);
}
