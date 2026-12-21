package io.github.b077as.summer.test;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.http.Headers;

import java.nio.charset.StandardCharsets;

/** What the application answered. */
public final class TestResponse {
    private static final Json77 JSON = Json77.builder().build();

    private final int status;
    private final Headers headers;
    private final byte[] body;

    TestResponse(int status, Headers headers, byte[] body) {
        this.status = status;
        this.headers = headers;
        this.body = body;
    }

    public int status() { return status; }

    /** The first value of a header, or null. */
    public String header(String name) { return headers.first(name); }

    public byte[] body() { return body; }

    public String text() { return new String(body, StandardCharsets.UTF_8); }

    /** The body read from JSON. In a named module the type's package has to be open to json77. */
    public <T> T json(Class<T> type) { return JSON.read(body, type); }

    /** Fails the test, showing the body, unless the status is this one. */
    public TestResponse expect(int expected) {
        if (status != expected) throw new AssertionError("expected " + expected + " but got " + status + ": " + text());
        return this;
    }
}
