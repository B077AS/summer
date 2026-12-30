---
title: Routes
group: Web
position: 100
description: Answer requests. What a method can take from a request, what it can answer, and how errors are sent.
---

A route is a method that answers one kind of request. Routes live in a class with `@Controller`:

```java Note.java
public record Note(long id, String text) {
}
```

```java NotesController.java
@Controller("/notes")
@RequiredArgsConstructor
public class NotesController {
    private final Notes notes;

    @Get
    public List<Note> all() {
        return notes.all();
    }

    @Get("/{id}")
    public Optional<Note> one(long id) {
        return notes.find(id);
    }

    @Delete("/{id}")
    public void remove(long id) {
        notes.remove(id);
    }
}
```

```java Notes.java
@Component
public class Notes {
    private final Map<Long, Note> notes = new ConcurrentHashMap<>();

    public List<Note> all() {
        return List.copyOf(notes.values());
    }

    public Optional<Note> find(long id) {
        return Optional.ofNullable(notes.get(id));
    }

    public void remove(long id) {
        notes.remove(id);
    }
}
```

The address is the one of the controller plus the one of the method: `GET /notes`, `GET /notes/7`, `DELETE /notes/7`.

There is `@Get`, `@Post`, `@Put`, `@Patch` and `@Delete`. Methods may be public or not.

Every request has a virtual thread of its own. So a route may wait for a database or another service in ordinary code, and the others go on.

## What a route can take

Summer sees from the name and the type of a parameter where it comes from. Most need no annotation:

| Parameter | Comes from |
|---|---|
| named like a `{part}` of the address | the address |
| text, a number, a date and the like | the query: `?search=milk` |
| `Optional` or `List` of these | the query, if it is there |
| any other class, in `@Post`, `@Put` and `@Patch` | the [body](#the-body), as JSON |
| `@Header("User-Agent") String` | a header |
| `@Cookie("theme") String` | a cookie |
| `Form`, `Upload` | a form, a [file](forms-and-files.md#uploads) |
| `InputStream` | the body as it arrives, [whatever it is](forms-and-files.md#without-a-form) |
| `Client` | who is asking: address, and whether it is HTTPS |
| `Request`, `Response` | everything, when you need full control |

If a parameter fits nothing, the build stops and says why.

### From the address

```java BooksController.java
@Controller("/shelves/{shelf}")
public class BooksController {

    @Get("/books/{isbn}")
    String book(String shelf, String isbn) {
        return isbn + " on " + shelf;
    }
}
```

If the value does not fit the type, such as `/notes/abc` for a `long`, the answer is a 400 and your method is not called.

### From the query

```java SearchController.java
@Controller("/search")
public class SearchController {

    // GET /search?words=beach&page=2&tag=sun&tag=sea
    @Get
    String search(String words, Optional<Integer> page, List<String> tag) {
        return words + ", page " + page.orElse(1) + ", tags " + tag;
    }
}
```

`words` is needed: without it the answer is a 400. `page` may be missing, and `tag` may come any number of times.

### The body

```java NewNote.java
import io.github.b077as.summer.web.Length;

public record NewNote(@Length(min = 1, max = 500) String text, Optional<String> color) {
}
```

```java AddController.java
@Controller("/notes")
public class AddController {

    @Post
    Note add(NewNote body) {
        return new Note(1, body.text());
    }
}
```

The request has to say `Content-Type: application/json`, or it is refused with a 415.

Everything in the body is needed, unless it is an `Optional`. `@Length`, `@Range`, `@Pattern` and `@Email` add rules. If something is wrong, the answer
names all of it, and your method is not called:

```json 400 Bad Request
{"status":400,"detail":"validation failed","errors":[{"field":"text","message":"required"}]}
```

> [!WARNING]
> A missing `int` or `boolean` cannot be told from `0` or `false`. Write `Integer` or `Boolean` for a value that has to be there.

## What a route can answer

| The method returns | The answer is |
|---|---|
| a record, a class, a list, a map | [JSON](json.md) |
| `String` | plain text |
| `Optional` | what is in it, or a 404 |
| nothing (`void`) | 204, without content. If the method takes the `Response`, it is what you put there |
| a class with `@View` | an HTML page |
| `Redirect` | another address |

The status is 200. For another one, or for a header, take the `Response` as well:

```java CreatedController.java
@Controller("/drafts")
public class CreatedController {

    @Post
    Note add(NewNote body, Response response) {
        response.status(Status.CREATED).header("Location", "/drafts/1");
        return new Note(1, body.text());
    }
}
```

## Errors

Throw one, from anywhere in your code:

```java
throw new NotFound("there is no note " + id);
```

```json 404 Not Found
{"status":404,"detail":"there is no note 9"}
```

| Throw | Status |
|---|---|
| `BadRequest` | 400 |
| `Unauthorized` | 401 |
| `Forbidden` | 403 |
| `NotFound` | 404 |
| `Conflict` | 409 |
| `HttpError` | any: `new HttpError(Status.GONE, "it was deleted")` |

The text goes to the client, so write it for them.

Any other exception is a 500, `{"status":500,"detail":"something went wrong"}`. The details are in your log, not in the answer.

[Errors](errors.md) has the whole story: what Summer answers by itself, and how to answer with your own JSON.

### Your own exceptions

A method with `@Catch` turns an exception of yours into an answer, for all routes:

```java OutOfStock.java
public class OutOfStock extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public OutOfStock(String product) {
        super(product);
    }
}
```

```java Errors.java
@Component
public class Errors {

    @Catch
    Conflict outOfStock(OutOfStock e) {
        return new Conflict("there is no " + e.getMessage() + " left");
    }
}
```

If several methods fit, the one for the closest type is used.
