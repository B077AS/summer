package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Status;

import java.util.Map;

/** Thrown by a handler to answer with a status; the message is sent to the client as the problem detail. */
public class HttpError extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Status status;

    public HttpError(Status status, String detail) {
        super(detail, null, false, false);
        this.status = status;
    }

    public Status status() { return status; }

    /** Headers the answer carries, such as {@code Retry-After}. */
    public Map<String, String> headers() { return Map.of(); }
}
