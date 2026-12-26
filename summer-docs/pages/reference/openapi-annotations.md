---
title: OpenAPI annotations
group: Reference
position: 970
description: Text, examples and errors for the description of your API, for those who do not write Javadoc.
---

These are in `summer-openapi`. Switch it on with `@Use(OpenApi.class)`. The guide is [API description](../web/api-description.md).

You need none of them for the description to exist: it comes from your routes and types, and from their Javadoc. Use these for texts that you do not want in Javadoc.

## `@Doc`

Text for a route, a class, a parameter or a field.

**Goes on:** a controller, a route, a parameter, a field, a class, or the application class for the title of the whole API.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the title of a route, or the description of anything else |
| `description` | text | none | the long text of a route |
| `produces` | text | none | the type of an answer that the route writes itself, such as `application/pdf` |

## `@Example`

A sample value, shown next to the field or parameter.

**Goes on:** a parameter or a field.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the sample |

## `@Failure`

An error that a route can answer with. It can be there several times. `@throws` in the Javadoc says the same.

**Goes on:** a route, or a controller for all of its routes.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | exception class | required | the exception. Its status comes from the class |
| `when` | text | none | when it happens |
| `status` | number | `0` | the status, only if the class does not say it |

## `@Hidden`

Leaves something out of the description. It still works as before.

**Goes on:** a controller or a route. **Values:** none.

```java RoomsController.java
@Controller("/rooms")
@Doc("The rooms of the hotel")
public class RoomsController {

    @Get("/{number}")
    @Doc(value = "Read one room", description = "Also those that are being cleaned.")
    @Failure(value = NotFound.class, when = "there is no room with that number")
    Room one(@Doc("the number on the door") @Example("12") int number) {
        return new Room(number, "sea");
    }

    @Get("/{number}/bill")
    @Doc(value = "The bill as a file", produces = "application/pdf")
    void bill(int number, Response response) {
        response.contentType("application/pdf").body(new byte[0]);
    }

    @Get("/check")
    @Hidden
    String check() {
        return "fine";
    }
}
```

```java Room.java
public record Room(@Example("12") int number, @Doc("what one sees from the window") String view) {
}
```

## `@DocsFor`

Keeps all these texts out of the controller. It is an interface with one method for each route you have something to say about, with the same name and parameters. A
method that fits no route does not compile.

**Goes on:** an interface or a class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | class | required | the controller |

```java GuestsController.java
@Controller("/guests")
public class GuestsController {

    @Delete("/{id}")
    void remove(long id) {
    }
}
```

```java GuestsDocs.java
@DocsFor(GuestsController.class)
interface GuestsDocs {

    @Doc("Remove a guest")
    void remove(@Doc("the guest's number") @Example("7") long id);
}
```
