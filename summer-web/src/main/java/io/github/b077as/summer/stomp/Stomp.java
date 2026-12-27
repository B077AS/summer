package io.github.b077as.summer.stomp;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.CurrentTransaction;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.WebSocket;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.HttpError;
import io.github.b077as.summer.web.JsonCodec;
import io.github.b077as.summer.web.Socket;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A small STOMP 1.2 broker on {@code /stomp}. Clients follow destinations under {@code /topic/}, which only the server
 * publishes to, and send to the destinations that have a {@link Topic} method. To use another path or to allow other web
 * origins, extend it: {@code @Socket("/ws") public class Ws extends Stomp}.
 * <p>
 * With {@code stomp.shared=true} and {@code events.store=database} or {@code redis}, what is sent reaches the clients of the application's other servers too.
 * <p>
 * Transactions, acknowledgements and STOMP heartbeats are not offered; the WebSocket's own pings keep connections honest.
 */
@Socket("/stomp")
public class Stomp implements SocketHandler {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.stomp");
    private static final String TOPICS = "/topic/";
    private static final int MAX_SUBSCRIPTIONS = 100;
    /** Of an id or a destination: a subscription keeps both, and its id goes out with every message. */
    private static final int MAX_NAME = 256;

    /** What a {@link Topic} method is registered as. */
    @FunctionalInterface
    public interface Receiver<T> {
        void receive(T message, Request request) throws Exception;
    }

    /** Decides whether the caller may subscribe to a destination; throws if not. */
    @FunctionalInterface
    public interface Subscriptions {
        void check(String destination) throws Exception;
    }

    private record Destination<T>(Class<T> type, Receiver<T> receiver) {
        void receive(Object message, Request request) throws Exception {
            receiver.receive(type.cast(message), request);
        }
    }

    private static final class Session {
        boolean connected;
        boolean gone;   // guarded by the session, as is adding a subscription
        final Map<String, String> subscriptions = new ConcurrentHashMap<>();   // id -> destination
    }

    private final JsonCodec json;
    private final Map<String, Destination<?>> destinations = new ConcurrentHashMap<>();
    private final Map<WebSocket, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Map<WebSocket, List<String>>> topics = new ConcurrentHashMap<>();
    private final AtomicLong messages = new AtomicLong();
    private Subscriptions allowed = destination -> { };
    /** Null unless {@code stomp.shared}. */
    private final Events.Relay others;

    public Stomp(Optional<JsonCodec> codec) {
        this.json = codec.orElseGet(Stomp::json77);
        this.others = Container.current(Settings.class).filter(Stomp::shared)
                .flatMap(s -> Container.current(Events.class)).map(events -> events.relay("summer.stomp." + getClass().getName(), this::arrived)).orElse(null);
    }

    private static boolean shared(Settings settings) {
        String shared = settings.get("stomp.shared", "false").strip();
        if (shared.equals("false")) return false;
        if (!shared.equals("true")) throw new ConfigException(List.of("stomp.shared: true or false"));
        if (settings.get("events.store", "memory").strip().equals("memory")) {
            throw new ConfigException(List.of("stomp.shared=true needs events.store=database or redis, which carries the messages to the other servers"));
        }
        return true;
    }

    private static JsonCodec json77() {
        Json77 json = Json77.builder().build();
        return new JsonCodec() {
            @Override public byte[] write(Object value) { return json.writeBytes(value); }

            @Override public Object read(byte[] bytes, java.lang.reflect.Type type) {
                return json.bind(json.parse(new String(bytes, StandardCharsets.UTF_8)), type);
            }
        };
    }

    /** Called by the generated wiring for each {@link Topic} method. */
    public <T> void on(String destination, Class<T> type, Receiver<T> receiver) {
        if (destinations.put(destination, new Destination<>(type, receiver)) != null) {
            throw new IllegalStateException("two @Topic methods for " + destination);
        }
    }

    /** Called by the generated wiring when something protects the application. */
    public void authorize(Subscriptions check) {
        this.allowed = check;
    }

    /**
     * Publishes to everyone following {@code destination}: a {@code String} as it is, anything else as JSON. A string cannot
     * hold the character NUL, which ends a message in this protocol: what came after it would be read as another one.
     * <p>
     * With {@code stomp.shared=true} this reaches those on the other servers too, and in a transaction it happens once that has committed. Do not
     * call it from a listener of a {@code @Shared} event then: each server would send it to all.
     */
    public void send(String destination, Object message) {
        if (!destination.startsWith(TOPICS)) throw new IllegalArgumentException("topics start with " + TOPICS + ": " + destination);
        if (message instanceof String text && text.indexOf('\0') >= 0) throw new IllegalArgumentException("a message cannot hold the character NUL");
        boolean plain = message instanceof String;
        if (others == null || !others.on()) {
            if (topics.containsKey(destination)) deliver(destination, plain, body(message));
            return;
        }
        String body = body(message);
        others.send((plain ? "t" : "j") + destination.length() + ":" + destination + body);
        CurrentTransaction tx = CurrentTransaction.get();
        if (tx == null) deliver(destination, plain, body);
        else tx.onCommit(() -> deliver(destination, plain, body));
    }

    private String body(Object message) { return message instanceof String text ? text : new String(json.write(message), StandardCharsets.UTF_8); }

    /** What {@link #send} said on another server: the kind of the message, how long the destination is, the destination, the message. */
    private void arrived(String text) {
        int colon = text.indexOf(':');
        int end = colon + 1 + Integer.parseInt(text.substring(1, colon));
        deliver(text.substring(colon + 1, end), text.charAt(0) == 't', text.substring(end));
    }

    private void deliver(String destination, boolean plain, String body) {
        Map<WebSocket, List<String>> followers = topics.get(destination);
        if (followers == null) return;
        String id = Long.toString(messages.incrementAndGet());
        followers.forEach((socket, subscriptions) -> {
            for (String subscription : subscriptions) {
                Map<String, String> headers = new LinkedHashMap<>();
                headers.put("subscription", subscription);
                headers.put("message-id", id);
                headers.put("destination", destination);
                headers.put("content-type", plain ? "text/plain;charset=utf-8" : "application/json");
                try {
                    socket.send(new StompFrame("MESSAGE", headers, body).text());
                } catch (IOException gone) {
                    forget(socket);
                }
            }
        });
    }

    @Override public List<String> protocols() { return List.of("v12.stomp"); }

    @Override public void open(WebSocket socket) { sessions.put(socket, new Session()); }

    @Override public void closed(WebSocket socket, int code, String reason) { forget(socket); }

    @Override public void message(WebSocket socket, String text) throws Exception {
        Session session = sessions.get(socket);
        if (session == null) return;
        StompFrame frame;
        try {
            frame = StompFrame.parse(text);
        } catch (IllegalArgumentException bad) {
            error(socket, bad.getMessage());
            return;
        }
        if (frame == null) return;
        boolean connect = frame.command().equals("CONNECT") || frame.command().equals("STOMP");
        if (connect == session.connected) {
            error(socket, connect ? "already connected" : "CONNECT first");
            return;
        }
        switch (frame.command()) {
            case "CONNECT", "STOMP" -> {
                String versions = frame.headers().getOrDefault("accept-version", "");
                if (!List.of(versions.split(",")).contains("1.2")) {
                    error(socket, "only STOMP 1.2 is spoken here");
                    return;
                }
                session.connected = true;
                socket.send(new StompFrame("CONNECTED", Map.of("version", "1.2", "heart-beat", "0,0"), "").text());
                return;
            }
            case "SUBSCRIBE" -> {
                String id = frame.headers().get("id");
                String destination = frame.headers().get("destination");
                if (id == null || destination == null || !destination.startsWith(TOPICS)) {
                    error(socket, "SUBSCRIBE needs an id and a destination under " + TOPICS);
                    return;
                }
                if (id.length() > MAX_NAME || destination.length() > MAX_NAME) {
                    error(socket, "an id or a destination has at most " + MAX_NAME + " characters");
                    return;
                }
                try {
                    allowed.check(destination);
                } catch (HttpError refused) {
                    error(socket, "not allowed");
                    return;
                }
                if (!follow(socket, session, destination, id)) {
                    error(socket, "too many subscriptions, or an id used twice");
                    return;
                }
            }
            case "UNSUBSCRIBE" -> {
                String id = frame.headers().get("id");
                String destination = id == null ? null : session.subscriptions.remove(id);
                if (destination != null) unfollow(socket, destination, id);
            }
            case "SEND" -> {
                Destination<?> destination = destinations.get(frame.headers().getOrDefault("destination", ""));
                if (destination == null) {
                    error(socket, "nothing receives that destination");
                    return;
                }
                Object message;
                try {
                    message = destination.type() == String.class ? frame.body()
                            : json.read(frame.body().getBytes(StandardCharsets.UTF_8), destination.type());
                } catch (RuntimeException bad) {
                    error(socket, "the message is not what this destination takes");
                    return;
                }
                try {
                    destination.receive(message, socket.request());
                } catch (BadRequest bad) {   // it broke a constraint
                    error(socket, "the message is not what this destination takes");
                    return;
                } catch (HttpError refused) {
                    error(socket, "not allowed");
                    return;
                } catch (Exception e) {
                    LOG.log(System.Logger.Level.WARNING, "@Topic method failed", e);
                    error(socket, "the message could not be handled");
                    return;
                }
            }
            case "DISCONNECT" -> { }
            default -> {
                error(socket, "command not offered");
                return;
            }
        }
        String receipt = frame.headers().get("receipt");
        if (receipt != null) socket.send(new StompFrame("RECEIPT", Map.of("receipt-id", receipt), "").text());
        if (frame.command().equals("DISCONNECT")) socket.close();
    }

    /** STOMP ends a connection after an error. */
    private void error(WebSocket socket, String message) throws IOException {
        socket.send(new StompFrame("ERROR", Map.of("message", message), "").text());
        socket.close();
        forget(socket);
    }

    private void forget(WebSocket socket) {
        Session session = sessions.remove(socket);
        if (session == null) return;
        synchronized (session) {
            session.gone = true;
            session.subscriptions.forEach((id, destination) -> unfollow(socket, destination, id));
        }
    }

    /** False if the subscription is one too many. A socket forgotten meanwhile, by a send that failed, follows nothing more. */
    private boolean follow(WebSocket socket, Session session, String destination, String id) {
        synchronized (session) {
            if (session.gone) return true;
            if (session.subscriptions.size() >= MAX_SUBSCRIPTIONS || session.subscriptions.putIfAbsent(id, destination) != null) return false;
            topics.compute(destination, (key, followers) -> {
                Map<WebSocket, List<String>> all = followers == null ? new ConcurrentHashMap<>() : followers;
                all.merge(socket, List.of(id), (old, more) -> java.util.stream.Stream.concat(old.stream(), more.stream()).toList());
                return all;
            });
            return true;
        }
    }

    private void unfollow(WebSocket socket, String destination, String id) {
        topics.computeIfPresent(destination, (key, followers) -> {
            followers.computeIfPresent(socket, (s, ids) -> {
                List<String> left = ids.stream().filter(one -> !one.equals(id)).toList();
                return left.isEmpty() ? null : left;
            });
            return followers.isEmpty() ? null : followers;
        });
    }
}
