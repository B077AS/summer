---
title: WebSocket and live updates
group: Web
position: 120
description: Send data to the browser when something happens, with server-sent events, a WebSocket, typed messages or STOMP, on one server or several.
---

There are four ways. Take the first one that is enough:

| You want | Take |
|---|---|
| to send news to the browser, one way | [server-sent events](#server-sent-events) |
| both ways, with your own messages as JSON | [`JsonSocket`](#messages-with-a-type) |
| both ways, in any format | [`SocketHandler`](#a-plain-websocket) |
| a client that already speaks STOMP | [STOMP](#stomp) |

## Server-sent events

An answer that does not end. It is an ordinary route:

```java ClockController.java
@Controller("/clock")
public class ClockController {

    @Get
    void clock(Response response) {
        response.events(events -> {
            while (true) {
                events.send("time", LocalTime.now().toString());
                Thread.sleep(1000);
            }
        });
    }
}
```

```js
const clock = new EventSource('/clock');
clock.addEventListener('time', e => console.log(e.data));
```

When the browser goes away, `send` throws an exception and the loop ends by itself. If the connection breaks, the browser connects again.

| Method | Sends |
|---|---|
| `send(data)` | a message without a name |
| `send(name, data)` | a message with a name |
| `send(id, name, data)` | also an id, which the browser sends back as `Last-Event-ID` when it connects again |
| `comment(text)` | something the browser ignores. Send one now and then if you have no news, to notice who has left |

The loop is on a virtual thread, so thousands of them can wait at the same time.

## Messages with a type

`JsonSocket` is for messages that look like this, in both directions:

```json
{"type": "SAY", "payload": {"text": "hello"}}
```

`connected` says who somebody is. What it returns stays with the connection, and `null` turns them away.

```java Say.java
import io.github.b077as.summer.web.Length;

public record Say(@Length(min = 1, max = 500) String text) {
}
```

```java Said.java
public record Said(String from, String text) {
}
```

```java Guest.java
public record Guest(String name) {
}
```

```java ChatSocket.java
@Socket("/chat")
public class ChatSocket extends JsonSocket<Guest> {

    @Override
    protected Guest connected(WebSocket socket) {
        return new Guest("guest " + (connections().size() + 1));
    }

    @Override
    protected void disconnected(Guest guest) {
        send(everybody -> true, "LEFT", guest);
    }

    @Receive("SAY")
    void say(Say message, Guest from) {
        send(everybody -> true, "SAID", new Said(from.name(), message.text()));
    }
}
```

`send` takes a condition that says who gets it: `guest -> !guest.equals(from)` is everybody but the sender.

The rules in the payload, such as `@Length`, are checked. If something is wrong, the sender gets this answer, and the connection stays open:

```json
{"type": "ERROR", "payload": {"of": "SAY", "status": 400, "detail": "validation failed", "errors": []}}
```

A `@Receive` method can be in any component, not only in the socket. With several sockets, say which one: `@Receive(value = "SAY", on = ChatSocket.class)`.

In the browser:

```js
const chat = new WebSocket('wss://' + location.host + '/chat');
chat.onmessage = e => console.log(JSON.parse(e.data));
chat.onopen = () => chat.send(JSON.stringify({type: 'SAY', payload: {text: 'hello'}}));
```

## A plain WebSocket

```java EchoSocket.java
@Socket("/echo")
public class EchoSocket implements SocketHandler {

    @Override
    public void message(WebSocket socket, String text) throws IOException {
        socket.send("you said " + text);
    }
}
```

Your methods for one connection never run at the same time, and they may wait for a database or anything else.

These you can write as well:

| Method | When, or what for |
|---|---|
| `open(socket)` | somebody has connected |
| `message(socket, text)` | a text has come |
| `message(socket, bytes)` | binary data has come |
| `closed(socket, code, reason)` | they are gone. Code 1006 means that the connection just broke |
| `allowOrigin(origin, request)` | whether a page from another website may connect. By itself only your own |
| `maxMessageBytes()` | the largest message for this socket. `0`, the default, is `server.max-message-bytes` |
| `compression()` | `true` compresses the messages. Leave it off if they hold secrets next to what others wrote |
| `protocols()` | the subprotocols you speak, the best first |

What a client has not read yet waits in memory, up to `server.max-unsent-bytes`. A client that is slower than that is disconnected, so that it cannot hold up
the others. Silent clients are asked whether they are still there, and dropped if not.

## STOMP

Some client libraries speak STOMP, a small protocol with topics that clients subscribe to. Add `Stomp.class` to your modules, and it is at `/stomp`.

```java News.java
@Component
@RequiredArgsConstructor
public class News {
    private final Stomp stomp;

    // a client sends to /app/news
    @Topic("/app/news")
    void received(Say message) {
        stomp.send("/topic/news", message);
    }
}
```

Clients can subscribe to everything that begins with `/topic/`, and only your application sends there. They can send only to addresses that have a `@Topic` method.

For another address than `/stomp`, make a socket of your own from it, in place of `Stomp.class` in your modules:

```java MyStomp.java
@Socket("/ws")
public class MyStomp extends Stomp {

    public MyStomp(Optional<JsonCodec> json) {
        super(json);
    }
}
```

## Who may connect

- Pages from other websites are refused. To allow one, override `allowOrigin`.
- With `summer-security`, `@Allow`, `@Can`, `@Public` and `@Limit` work on sockets and on their messages as they do on routes. When a user logs out, their
  sockets are closed.

## Several servers

A client is connected to one server, and `send` reaches the clients of that one. To reach all of them, do not send at once: publish an event that is `@Shared`. It happens on every server,
and each one sends to its own clients.

```java Posted.java
@Shared
public record Posted(String room, String text) {
}
```

```java Visitor.java
public record Visitor(String room) {
}
```

```java RoomSocket.java
@Socket("/rooms")
@RequiredArgsConstructor
public class RoomSocket extends JsonSocket<Visitor> {
    private final Events events;

    @Override
    protected Visitor connected(WebSocket socket) {
        // a page connects to /rooms?garden
        return new Visitor(socket.request().rawQuery());
    }

    @Receive("SAY")
    void say(Say message, Visitor from) {
        events.publish(new Posted(from.room(), message.text()));
    }

    // runs on every server
    @On
    void posted(Posted event) {
        send(visitor -> visitor.room().equals(event.room()), "SAID", event);
    }
}
```

```properties
events.store=database
```

With [Redis](../data/redis.md) it is `events.store=redis`. Without that line the same code runs on one server, and needs neither. A stream of server-sent events can listen to such an event in
the same way.

With STOMP there is nothing to change in the code. This line makes `stomp.send` reach the clients of all servers:

```properties
stomp.shared=true
```

Do not do both: a listener of a `@Shared` event that calls `stomp.send` would send the message once for every server.

What to know about it:

- **It takes a moment.** On PostgreSQL about 10 milliseconds, with Redis less, elsewhere up to a quarter of a second, which is how often each server looks (`events.poll`).
- **It is news, not storage.** A server that is down misses what happens meanwhile. What must not be lost belongs in a table, or in a [job](../jobs/jobs.md).
- **`connections()` knows only the clients of its own server.**
