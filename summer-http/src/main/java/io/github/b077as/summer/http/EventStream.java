package io.github.b077as.summer.http;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Server-sent events: what a browser's {@code EventSource} reads. Each call reaches the client at once, and throws when
 * the client is gone, which is how the source learns to stop.
 *
 * <pre>{@code
 * response.events(events -> {
 *     while (true) events.send(queue.take());
 * });
 * }</pre>
 */
public final class EventStream {
    /** Runs on the request's thread for as long as the stream is to stay open. */
    @FunctionalInterface
    public interface Source {
        void run(EventStream events) throws IOException, InterruptedException;
    }

    private final OutputStream out;

    EventStream(OutputStream out) { this.out = out; }

    public void send(String data) throws IOException { send(null, null, data); }

    public void send(String event, String data) throws IOException { send(null, event, data); }

    /** @param id what the browser sends back as {@code Last-Event-ID} when it reconnects, or null */
    public void send(String id, String event, String data) throws IOException {
        StringBuilder text = new StringBuilder();
        if (id != null) text.append("id: ").append(oneLine(id)).append('\n');
        if (event != null) text.append("event: ").append(oneLine(event)).append('\n');
        // a line break inside the data would otherwise start a field, or a whole event, of its own
        for (String line : data.split("\r\n|\r|\n", -1)) text.append("data: ").append(line).append('\n');
        write(text.append('\n'));
    }

    /** A line the browser ignores; send one now and then to find out that a client has left. */
    public void comment(String comment) throws IOException {
        write(new StringBuilder(": ").append(oneLine(comment)).append("\n\n"));
    }

    private void write(StringBuilder text) throws IOException {
        out.write(text.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String oneLine(String s) {
        if (s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0 || s.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("an id, event name or comment is a single line");
        }
        return s;
    }
}
