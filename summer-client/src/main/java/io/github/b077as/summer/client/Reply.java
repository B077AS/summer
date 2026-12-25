package io.github.b077as.summer.client;

import io.github.b077as.summer.http.Headers;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.JsonCodec;

import java.nio.charset.StandardCharsets;

/** What a service answered. */
public final class Reply {
    private final Transport.Received received;
    private final JsonCodec json;

    Reply(Transport.Received received, JsonCodec json) {
        this.received = received;
        this.json = json;
    }

    public int status() { return received.status(); }

    /** A 2xx status. */
    public boolean ok() { return received.status() / 100 == 2; }

    public Version version() { return received.version(); }

    public Headers headers() { return received.headers(); }

    public byte[] body() { return received.body(); }

    public String text() { return new String(received.body(), StandardCharsets.UTF_8); }

    /** The body read as {@code type}. An answer that is not 2xx is not one, and throws. */
    public <T> T json(Class<T> type) {
        if (!ok()) throw new Failed(this);
        try {
            return type.cast(json.read(received.body(), type));
        } catch (BadRequest e) {   // as it is, a route would tell its own caller that the request was wrong
            throw new IllegalStateException("the service did not answer with a " + type.getSimpleName() + ": " + e.getMessage(), e);
        }
    }

    /** The service answered with something other than success. */
    public static final class Failed extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final int status;

        Failed(Reply reply) {
            super("the service answered " + reply.status());     // not the body: it may hold anything, and this gets logged
            status = reply.status();
        }

        public int status() { return status; }
    }
}
