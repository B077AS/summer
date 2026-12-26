package io.github.b077as.summer.http;

import java.io.IOException;

/**
 * The body of a request did not arrive as it should. Let it pass: the client then gets {@link #status()}, and the log no
 * stack trace, as it is nobody's bug.
 */
public final class BodyException extends IOException {
    private static final long serialVersionUID = 1L;
    private final int status;

    BodyException(int status, String reason) {
        super(reason);
        this.status = status;
    }

    /** 400 when it broke off or was malformed, 408 too slow, 413 too large, 503 no memory left for it. */
    public int status() { return status; }
}
