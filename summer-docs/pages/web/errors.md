---
title: Errors
group: Web
position: 102
description: What a client gets when something goes wrong, how to throw your own errors, and how to answer with your own JSON.
---

When a request goes wrong, the answer says so with a status and a short JSON, known as "problem details":

```json 404 Not Found
{"status":404,"detail":"there is no note 9"}
```

It works without any code from you. You can throw errors with your own words, and you can replace the JSON with yours.

## Throwing one

Throw one from anywhere in your code, in a route or far below it:

```java Main.java
@App
@Use(ServerModule.class)
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```java NotesController.java
@Controller("/notes")
public class NotesController {
    @Get("/{id}")
    String one(long id) {
        throw new NotFound("there is no note " + id);
    }
}
```

| Throw | Status |
|---|---|
| `BadRequest` | 400 |
| `Unauthorized` | 401 |
| `Forbidden` | 403 |
| `NotFound` | 404 |
| `Conflict` | 409 |
| `HttpError` | any: `new HttpError(Status.GONE, "it was deleted")` |

The text goes to the client as `detail`, so write it for them. Do not put into it what they may not know.

For headers of its own, extend `HttpError`:

```java ComeBackLater.java
public class ComeBackLater extends HttpError {
    private static final long serialVersionUID = 1L;

    public ComeBackLater() {
        super(Status.SERVICE_UNAVAILABLE, "try again in a minute");
    }

    @Override
    public Map<String, String> headers() {
        return Map.of("Retry-After", "60");
    }
}
```

## What Summer answers by itself

| Status | When | `detail`, for example |
|---|---|---|
| 400 | a value of the path, the query, a header or a cookie is missing or does not fit | `invalid value for id`, `missing query parameter words` |
| 400 | the body is not the JSON the route takes | `invalid JSON body at $.text` |
| 400 | a rule such as `@Length` is broken | `validation failed` |
| 401 | the route needs a login, or the login is wrong | `login required`, `wrong login or password` |
| 403 | logged in but not allowed, or a form sent from another website | `not allowed` |
| 404 | no route has this address, or a route gave an empty `Optional` | `no such resource`, `not found` |
| 405 | the address has routes, but not for this method. The header `Allow` names them | `method not allowed` |
| 413 | the body is larger than the route's [`@MaxBody`](forms-and-files.md) | `body too large` |
| 415 | the body has the wrong `Content-Type` | `send Content-Type: application/json` |
| 429 | a [`@Limit`](../security/permissions.md), or too many logins. The header `Retry-After` says how long to wait | `too many requests, try again later` |
| 500 | an exception that nobody catches | `something went wrong` |
| 503 | Summer cannot do it right now, such as too many uploads at once, or Redis is away | `too many uploads at the moment` |

A broken rule also names every field, so that a form can show each mistake where it is:

```json 400 Bad Request
{"status":400,"detail":"validation failed","errors":[{"field":"text","message":"at least 1 characters"}]}
```

## Exceptions that nobody catches

Any other exception is a 500:

```json 500 Internal Server Error
{"status":500,"detail":"something went wrong"}
```

The client learns nothing about your code. The exception is in your log with its stack trace. Cookies and other headers that the route had set are not sent, so a half-done answer does not log anybody in or stay in a cache.

## Your own exceptions

Your code does not have to know about HTTP. It throws its own exceptions, and a method with `@Catch` says what they mean for a client, once for all routes:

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

The method goes into a `@Component` or a `@Controller`. It takes the exception, and may take `Request` and `Response`. If several methods fit, the one for the closest type is used.

This is also how errors of the database get a meaning. Without a method, a [`DataException.Duplicate`](../data/tables-and-queries.md#when-something-goes-wrong) is a 500.

## Your own JSON

To answer with your own shape, write the record you want and catch `HttpError`, which all errors in the table above are, except the 500:

```java ApiError.java
public record ApiError(int code, String message, List<Invalid.Violation> fields) {
}
```

```java ApiErrors.java
@Component
@Slf4j
public class ApiErrors {

    @Catch
    ApiError known(HttpError e, Response response) {
        response.status(e.status());
        return new ApiError(e.status().code(), e.getMessage(), List.of());
    }

    @Catch
    ApiError wrongFields(Invalid e, Response response) {
        response.status(e.status());
        return new ApiError(e.status().code(), e.getMessage(), e.violations());
    }

    @Catch
    ApiError bug(Exception e, Response response) {
        log.error("a request failed", e);
        response.status(Status.INTERNAL_SERVER_ERROR);
        return new ApiError(500, "something went wrong", List.of());
    }
}
```

```json 404 Not Found
{"code":404,"message":"there is no note 9","fields":[]}
```

- **Take `Response` and set the status.** It starts at 500. What the method returns is the body.
- **`HttpError`** covers what you throw, what Summer answers by itself, and what your other methods translate to. `Errors` above still says `Conflict`, and the client gets it as an `ApiError`.
- **`Invalid`** is the 400 of a broken rule. Without its own method it goes to the one for `HttpError`, and the list of fields is not in your answer.
- **`Exception`** is for your bugs. **Log them there:** what a method catches, Summer does not log. Do not send the message of such an exception, it can hold names of tables or other people's data.
- **Headers stay.** `Retry-After` and the other headers of an error are sent although you write the body.

A test shows what a client gets:

```java ErrorsTest.java
@SummerTest(Main.class)
class ErrorsTest {

    @Test
    void aMissingNoteIsSaidInOurWords(TestClient client) {
        ApiError error = client.get("/notes/9").send().expect(404).json(ApiError.class);

        assertEquals("there is no note 9", error.message());
    }
}
```

## Pages for browsers

In a website, a `@Catch` method can return a [page](../pages/templates.md). It gets the status of the error:

```java Main.java
@App
@Use({ServerModule.class, Pages.class})
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```html templates/oops.html
<h1>{status}</h1>
<p>{text}</p>
```

```java Oops.java
@View("oops")
@Getter
@Setter
@AllArgsConstructor
public class Oops {
    private int status;
    private String text;
}
```

```java PageErrors.java
@Component
public class PageErrors {

    @Catch
    Oops missing(NotFound e) {
        return new Oops(e.status().code(), e.getMessage());
    }
}
```

Only a client that asks for HTML, as browsers do, gets the page. A script or an app is answered as if the method were not there, here by the `ApiErrors` above.

```java PagesForErrorsTest.java
@SummerTest(Main.class)
class PagesForErrorsTest {

    @Test
    void aBrowserGetsAPageAndAProgramGetsJson(TestClient client) {
        String page = client.get("/notes/9").header("Accept", "text/html").send().expect(404).text();
        String json = client.get("/notes/9").header("Accept", "application/json").send().expect(404).text();

        assertTrue(page.contains("<h1>404</h1>"));
        assertTrue(json.startsWith("{"));
    }
}
```

## In the API description

The [API description](api-description.md) reads your `@Catch` methods, and shows for each status the record that is really sent. A method that returns nothing writes the answer by itself, so no record is shown for it.

## Where `@Catch` does not reach

- **Answers from the server, before there is a route:** a request that is not valid HTTP, a body over [`server.max-body-bytes`](../reference/settings.md), too much held by all requests together, a server that is stopping. These are plain text or empty.
- **WebSocket messages.** A [`@Receive`](live-updates.md) method that fails answers with a message of type `ERROR`, which has its own shape.
- **Other sites.** A method in a component counts for all [sites](several-sites.md). One in a controller counts for the site of that controller.
