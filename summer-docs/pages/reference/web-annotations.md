---
title: Web annotations
group: Reference
position: 920
description: Every annotation for routes, parameters, checks, errors, several sites, WebSocket and STOMP.
---

These are in `summer-web`, which comes with `summer-starter`. The guide is [Routes](../web/routes.md).

## `@Controller`

A component whose methods answer requests.

**Goes on:** a class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the start of all addresses in this class |
| `site` | text | none | which [`@Site`](#site) it belongs to. Without it, the main one |

## `@Get`

Answers `GET`: reading. It should change nothing.

**Goes on:** a method of a controller.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the address after that of the controller. `{name}` is a part that varies |

## `@Post`

Answers `POST`: adding something, or doing something.

**Goes on:** a method of a controller.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the address, as with `@Get` |

## `@Put`

Answers `PUT`: replacing something.

**Goes on:** a method of a controller.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the address, as with `@Get` |

## `@Patch`

Answers `PATCH`: changing a part of something.

**Goes on:** a method of a controller.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the address, as with `@Get` |

## `@Delete`

Answers `DELETE`: removing something.

**Goes on:** a method of a controller.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the address, as with `@Get` |

All of them together:

```java BooksController.java
@Controller("/books")
public class BooksController {
    private final Map<Long, Book> books = new ConcurrentHashMap<>();

    @Get
    List<Book> all() {
        return List.copyOf(books.values());
    }

    @Get("/{id}")
    Optional<Book> one(long id) {
        return Optional.ofNullable(books.get(id));
    }

    @Post
    Book add(Book body) {
        books.put(body.id(), body);
        return body;
    }

    @Put("/{id}")
    Book replace(long id, Book body) {
        books.put(id, body);
        return body;
    }

    @Patch("/{id}/title")
    void rename(long id, NewTitle body) {
        books.computeIfPresent(id, (key, book) -> new Book(id, body.title()));
    }

    @Delete("/{id}")
    void remove(long id) {
        books.remove(id);
    }
}
```

```java Book.java
public record Book(long id, String title) {
}
```

```java NewTitle.java
public record NewTitle(String title) {
}
```

## `@MaxBody`

How large the body of a request to this route may be. Without it, `server.max-body-bytes` counts, which is 1 MB. More is answered with 413.

**Goes on:** a method with `@Post`, `@Put` or `@Patch` that reads the body.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | a size: `500KB`, `20MB`, `2GB`, or a plain number of bytes. 1 KB is 1024 bytes |

```java ScansController.java
@Controller("/scans")
public class ScansController {

    @Post
    @MaxBody("50MB")
    long add(Upload scan) {
        return scan.size();
    }
}
```

An `Upload` or an `InputStream` does not need the memory for it: see [large files](../web/forms-and-files.md#large-files). A class that is read from JSON does.
A small size is a limit too: `@MaxBody("1KB")`.

## `@Header`

The value of a request header.

**Goes on:** a route parameter: `String`, or `Optional<String>` if it may be missing.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the name of the header, in any case |

## `@Cookie`

The value of a cookie. `SetCookie` writes one.

**Goes on:** a route parameter: `String`, or `Optional<String>` if it may be missing.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the name of the cookie |

```java VisitController.java
@Controller("/visit")
public class VisitController {

    @Get
    String visit(@Header("User-Agent") Optional<String> browser, @Cookie("theme") Optional<String> theme) {
        return browser.orElse("unknown") + ", " + theme.orElse("light");
    }
}
```

## `@Length`

How long a text may be, or how many elements a list, set or array may have.

**Goes on:** the type, wherever it is written: a field, a record component, a route parameter, inside `List<...>`.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `min` | number | `0` | at least this many |
| `max` | number | none | at most this many |

> [!NOTE]
> `summer-data` has a `@Length` as well, for the size of a column. This one works there too, so you rarely need both.

## `@Range`

The smallest and the largest allowed number. Both are allowed themselves.

**Goes on:** the type of a number.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `min` | number | none | not smaller than this |
| `max` | number | none | not larger than this |

## `@Pattern`

The whole text has to match a regular expression.

**Goes on:** the type `String`.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the regular expression |

> [!WARNING]
> A badly written expression can take very long on a text made for it. Put a `@Length` next to it: that is checked first.

## `@Email`

The text has to look like a mail address. Whether it exists, you only learn by sending mail to it.

**Goes on:** the type `String`. **Values:** none.

The checks together:

```java SignUp.java
import io.github.b077as.summer.web.Length;

public record SignUp(
        @Length(min = 3, max = 32) @Pattern("[a-z0-9]+") String name,
        @Email String email,
        @Range(min = 18, max = 120) Integer age,
        @Length(max = 5) List<@Length(max = 20) String> interests) {
}
```

## `@Catch`

Turns an exception into an answer, for every route. If several methods fit, the closest type is used. What a method throws is answered by another
method if one fits. More, and how to answer with your own JSON, in [Errors](../web/errors.md).

**Goes on:** a method of a controller or a component. It takes the exception, and may take `Request` and `Response`. It returns an `HttpError`
or a page, or it takes `Response`, sets the status and returns the body, such as a record of yours. **Values:** none.

```java Errors.java
@Component
public class Errors {

    @Catch
    HttpError slow(TimeoutException e) {
        return new HttpError(Status.SERVICE_UNAVAILABLE, "try again in a minute");
    }
}
```

## `@Site`

A further website in the same application, with routes of its own. It answers for its own host name or its own port. Write it several times for several.

**Goes on:** the application class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the name, used by `@Controller(site = ...)` and in the settings |
| `use` | classes | none | controllers from libraries that this site serves too |

```java TwoSites.java
@App
@Use({ServerModule.class, Stomp.class})
@Site("blog")
public class TwoSites {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```java BlogController.java
@Controller(value = "/posts", site = "blog")
public class BlogController {

    @Get
    String posts() {
        return "nothing yet";
    }
}
```

```properties
server.sites.blog.domain=blog.example.com
```

## `@Socket`

A WebSocket. The class implements `SocketHandler`, or extends `JsonSocket` for messages with a type.

**Goes on:** a class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the address |
| `site` | text | none | which [`@Site`](#site) it belongs to |

```java Echo.java
@Socket("/echo")
public class Echo implements SocketHandler {

    @Override
    public void message(WebSocket socket, String text) throws java.io.IOException {
        socket.send("you said " + text);
    }
}
```

## `@Receive`

Receives one type of message of a `JsonSocket`: `{"type": "TYPING", "payload": {...}}`.

**Goes on:** a method of the socket or of any component. It may take the payload, what `connected` returned for the sender, and the `WebSocket`, in any order.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the `type` in the message |
| `on` | class | `JsonSocket` | which socket. Only needed if there are several, and the method is not in one of them |

```java Chat.java
@Socket("/chat")
public class Chat extends JsonSocket<String> {

    @Override
    protected String connected(WebSocket socket) {
        return "guest";
    }

    @Receive("SAY")
    void say(Line line, String from) {
        send(everybody -> true, "SAID", new Line(from + ": " + line.text()));
    }
}
```

```java Line.java
public record Line(String text) {
}
```

## `@Topic`

Receives what clients send to a STOMP destination. Needs `@Use(Stomp.class)`.

**Goes on:** a method of a component. It takes the message, and may take the `Request` that opened the connection.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the destination |

```java Room.java
@Component
@RequiredArgsConstructor
public class Room {
    private final Stomp stomp;

    @Topic("/app/room")
    void message(Line line) {
        stomp.send("/topic/room", line);
    }
}
```
