package io.github.b077as.summer.http;

import java.io.IOException;
import java.io.OutputStream;

/** Produces a response body incrementally. Called on the handler thread after the handler returned; {@code flush()} pushes data to the client now (server-sent events). */
@FunctionalInterface
public interface BodyWriter {
    void writeTo(OutputStream out) throws IOException;
}
