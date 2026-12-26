package io.github.b077as.summer.web;

import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.http.WebSocket;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * A WebSocket that speaks {@code {"type": "...", "payload": ...}} in both directions. {@link Receive} methods, here or in
 * any component, get the messages.
 *
 * <pre>{@code
 * @Socket("/ws")
 * public class Members extends JsonSocket<Member> {
 *     @Override
 *     protected Member connected(WebSocket socket) {
 *         return new Member(Auth.id());
 *     }
 * }
 * }</pre>
 *
 * A message that cannot be handled is answered with the type {@code ERROR} and
 * {@code {"of": type, "status": 400, "detail": "..."}}, and the socket stays open.
 *
 * @param <C> what is kept for each connection, best a record; {@code WebSocket} if there is nothing to keep
 */
public abstract class JsonSocket<C> implements SocketHandler {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.web");

    /** The payload of the message at hand. */
    @FunctionalInterface
    public interface Payload {
        /** Throws {@link BadRequest} if there is none or it is no {@code type}. */
        <T> T as(Class<T> type);
    }

    /** What a {@link Receive} method is registered as. */
    @FunctionalInterface
    public interface Receiver<C> {
        void receive(Payload payload, C from, WebSocket socket) throws Exception;
    }

    private final Map<String, Receiver<C>> receivers = new ConcurrentHashMap<>();
    private final Map<WebSocket, C> connections = new ConcurrentHashMap<>();
    private volatile JsonCodec json;

    protected JsonSocket() { }

    /** Who a new connection is, or null to refuse it. No message of it arrives before this has returned. */
    protected abstract C connected(WebSocket socket) throws Exception;

    /** A connection that {@link #connected} let in is gone. The same user may have another one open. */
    protected void disconnected(C who) throws Exception { }

    /** Called by the generated wiring for each {@link Receive} method. */
    public final void on(String type, Receiver<C> receiver) {
        if (receivers.putIfAbsent(type, receiver) != null) throw new IllegalStateException("two @Receive methods for " + type);
    }

    /** The router's codec. */
    final void codec(JsonCodec codec) { this.json = codec; }

    // ---- sending

    /** Sends to every connection that {@code to} accepts; the JSON is written once. Null is no payload. */
    public final void send(Predicate<? super C> to, String type, Object payload) {
        String[] text = new String[1];
        connections.forEach((socket, who) -> {
            if (!to.test(who)) return;
            if (text[0] == null) text[0] = text(type, payload);
            deliver(socket, text[0]);
        });
    }

    /** Sends to one connection. */
    public final void send(WebSocket to, String type, Object payload) { deliver(to, text(type, payload)); }

    /** Ends every connection that {@code who} accepts. @param code 1000, or 3000 to 4999 for the application's own */
    public final void close(Predicate<? super C> who, int code, String reason) {
        connections.forEach((socket, one) -> {
            if (who.test(one)) socket.close(code, reason);
        });
    }

    /** What is kept for each open connection, as of now. */
    public final List<C> connections() {
        return connections.entrySet().stream().filter(e -> e.getKey().isOpen()).map(Map.Entry::getValue).toList();
    }

    private String text(String type, Object payload) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("type", type);
        if (payload != null) message.put("payload", payload);
        return new String(json.write(message), StandardCharsets.UTF_8);
    }

    private static void deliver(WebSocket socket, String text) {
        try {
            socket.send(text);
        } catch (IOException gone) {   // closed() is on its way
            LOG.log(System.Logger.Level.DEBUG, "a message was not sent: {0}", gone.toString());
        }
    }

    // ---- receiving

    @Override public final void open(WebSocket socket) throws Exception {
        C who;
        try {
            who = connected(socket);
        } catch (HttpError refused) {
            who = null;
        }
        if (who == null) socket.close(1008, "refused");
        else connections.put(socket, who);
    }

    @Override public final void closed(WebSocket socket, int code, String reason) throws Exception {
        C who = connections.remove(socket);
        if (who != null) disconnected(who);
    }

    /** Binary messages are not part of this protocol: the socket is closed. */
    @Override public void message(WebSocket socket, byte[] binary) throws Exception { socket.close(1003, "text only"); }

    @Override public final void message(WebSocket socket, String text) {
        C from = connections.get(socket);
        if (from == null) return;
        String known = null;   // the client's own text is neither logged nor sent back
        try {
            JsonCodec.Parts parts = json.open(text);
            String type = (String) parts.read("type", String.class);
            if (type == null) throw new BadRequest("a message needs a type");
            Receiver<C> receiver = receivers.get(type);
            if (receiver == null) throw new NotFound("nothing receives this type");
            known = type;
            receiver.receive(new Payload() {
                @Override public <T> T as(Class<T> wanted) {
                    T value = wanted.cast(parts.read("payload", wanted));
                    if (value == null) throw new BadRequest("a payload is required");
                    return value;
                }
            }, from, socket);
        } catch (HttpError e) {
            LOG.log(System.Logger.Level.DEBUG, "message {0} refused with {1}", known, e.status().code());
            refuse(socket, known, e);
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "@Receive(\"" + known + "\") failed", e);
            refuse(socket, known, new HttpError(Status.INTERNAL_SERVER_ERROR, "the message could not be handled"));
        }
    }

    private void refuse(WebSocket socket, String type, HttpError error) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (type != null) payload.put("of", type);
        payload.put("status", error.status().code());
        payload.put("detail", error.getMessage());
        if (error instanceof Invalid invalid) payload.put("errors", invalid.violations());
        String retry = error.headers().get("Retry-After");
        if (retry != null && retry.matches("\\d{1,18}")) payload.put("retryAfter", Long.parseLong(retry));
        send(socket, "ERROR", payload);
    }
}
