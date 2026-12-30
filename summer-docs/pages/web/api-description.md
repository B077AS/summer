---
title: API description and Swagger UI
group: Web
position: 150
description: Get an OpenAPI description and Swagger UI from your routes, without annotations, and add texts and examples to it.
---

Add `summer-openapi` to your `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-openapi</artifactId>
</dependency>
```

And one line to your modules:

```java Modules.java
@Use({
        ServerModule.class,
        OpenApi.class
})
public class Modules {
}
```

Then Swagger UI is at `/docs`, and the description for other programs at `/openapi.json`.

You have to write nothing for that. The build reads your routes: addresses, parameters, types, what is needed and what is not, the rules like `@Length`, and
most errors.

## Add texts

**With Javadoc.** The first sentence is the title of the route:

```java RoomsController.java
/** The rooms of the hotel. */
@Controller("/rooms")
public class RoomsController {

    /**
     * Reads one room. Rooms that are being cleaned are there as well.
     *
     * @param number the number on the door
     * @throws NotFound there is no such room
     */
    @Get("/{number}")
    Room one(int number) {
        if (number > 100) {
            throw new NotFound("there is no room " + number);
        }
        return new Room(number, "sea");
    }
}
```

```java Room.java
/**
 * @param number the number on the door
 * @param view   what one sees from the window
 */
public record Room(int number, String view) {
}
```

**With annotations,** if you want no Javadoc: `@Doc`, `@Example` and `@Failure`.

**In a place of their own,** so that the controller stays short. That is an interface with `@DocsFor`, or files in `src/main/resources/api-docs/`:

| File | Is |
|---|---|
| `RoomsController.md` | the text about the controller |
| `RoomsController.one.md` | the long text about the route `one` |
| `RoomsController.one.200.json` | an example of an answer |
| `RoomsController.add.request.json` | an example of a body |

Examples are compared with your types: one that no longer fits stops the build.

Write each thing in one place only. If the build finds it in two, it stops and names both.

All annotations are in [OpenAPI annotations](../reference/openapi-annotations.md).

## Errors

What a route throws is listed when the route says so, with `@throws` or `@Failure`. The status comes from the class: `NotFound` is a 404. A 400 for wrong input,
a 404 for an empty `Optional`, and a 401 or 403 behind a login are there by themselves. If you answer errors with [your own JSON](errors.md#your-own-json),
the description shows yours.

## Title and version

```properties
openapi.title=Beach Hotel
openapi.version=2.1
```

## Who may see it

With `summer-security`, both addresses need a login like everything else. To open them:

```java ApiRules.java
@Component
public class ApiRules implements SecurityRules {

    @Override
    public void rules(Rules rules) {
        rules.open("/docs", "/docs/**", "/openapi.json");
    }
}
```

To have none in production, set `openapi.enabled=false` there.

The build also writes the description to `target/openapi.json`. Keep a copy in Git, and a review shows how an API changes.
