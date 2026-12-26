---
title: Forms, files and cookies
group: Web
position: 110
description: Read forms and uploads, send a file, set a cookie, limit how much a client may send, and serve static files.
---

## Forms

A form that a browser sends is a `Form`:

```java SubscribeController.java
@Controller("/subscribe")
public class SubscribeController {

    @Post
    String subscribe(Form form) {
        String email = form.field("email").orElseThrow(() -> new BadRequest("the email is missing"));
        List<String> topics = form.fields("topic");
        return email + " gets news about " + topics;
    }
}
```

| Method | Gives |
|---|---|
| `field(name)` | the value, or empty |
| `fields(name)` | all values of that name, such as several checkboxes |
| `file(name)` | the [file](#uploads), or empty |
| `files(name)` | all files of that name |

For a form in a page there is something better, which checks the values and shows the mistakes next to the fields: [`Input<T>`](../pages/page-forms.md).

> [!NOTE]
> Forms sent from another website are refused with a 403, because a browser sends them without asking the user. You need no tokens in your forms. To let
> a site of yours do it, name it in `web.cors.origins`.

## Uploads

Take an `Upload`. The name of the parameter is the name of the field:

```java PhotosController.java
@Controller("/photos")
public class PhotosController {
    private static final Path FOLDER = Path.of("photos");

    // <form method="post" enctype="multipart/form-data"> <input type="file" name="photo">
    @Post
    String add(Upload photo) throws IOException {
        if (!photo.contentType().equals("image/png")) {
            throw new BadRequest("only PNG, please");
        }
        String name = UUID.randomUUID() + ".png";
        Files.createDirectories(FOLDER);
        Files.write(FOLDER.resolve(name), photo.bytes());
        return "saved " + photo.size() + " bytes as " + name;
    }

    @Post("/many")
    int addMany(List<Upload> photos) {
        return photos.size();
    }
}
```

`Optional<Upload>` is a file that may be missing.

> [!WARNING]
> `photo.filename()` and `photo.contentType()` are what the client says. Show the name if you like, but never use it as a path: make one up, as above.

An upload is held in memory, so there is a limit of 1 MB. For more, set:

```properties
server.max-body-bytes=20000000
```

What all requests hold together is limited as well, to a quarter of the memory. Whoever comes on top gets a 503 and can try again.

## Send a file

```java InvoiceController.java
@Controller("/invoices")
public class InvoiceController {

    @Get("/{number}")
    void invoice(int number, Response response) {
        byte[] pdf = new byte[0];
        response.contentType("application/pdf")
                .header("Content-Disposition", "attachment; filename=\"invoice-" + number + ".pdf\"")
                .body(pdf);
    }
}
```

## Cookies

```java ThemeController.java
@Controller("/theme")
public class ThemeController {

    @Get
    String theme(@Cookie("theme") Optional<String> theme) {
        return theme.orElse("light");
    }

    @Post
    void choose(String name, Response response) {
        SetCookie.of("theme", name).maxAge(Duration.ofDays(365)).addTo(response);
    }

    @Delete
    void forget(Response response) {
        SetCookie.expired("theme").addTo(response);
    }
}
```

A cookie is safe unless you say otherwise: only sent over HTTPS, not readable by scripts, and not sent along from other sites.

| Method | Effect |
|---|---|
| `maxAge(time)` | how long it lasts. Without it, until the browser is closed |
| `path("/shop")` | only for addresses below this. Without it, for all |
| `domain("example.com")` | also for its subdomains |
| `sameSite(...)` | `LAX`, the default: other sites can link to you. `STRICT`: not even that. `NONE`: sent from everywhere |
| `readableByScript()` | JavaScript may read it |
| `insecure()` | also sent without HTTPS |

To know who is logged in, do not build your own cookie: that is what [login](../security/login.md) is for.

## Static files

What is in `src/main/resources/static/` is served as it is: `static/css/site.css` is `/css/site.css`, and `static/index.html` is `/`. There is nothing to
switch on. If a route has the same address, the route wins.

Browsers keep a file, and ask each time whether it has changed. For files that never change under the same name, such as `app.3f9a1c.js`:

```properties
web.static.cache-control=public, max-age=31536000
```

A folder on the server instead of the one in the jar:

```properties
web.static.dir=/var/www/files
```

An empty `web.static.dir=` serves none.

## Calls from other websites

A script on another site may not read your answers, unless you allow that site. This is called CORS:

```properties
web.cors.origins=https://app.example.com,http://localhost:5173
web.cors.credentials=true
```

All values are in the [settings](../reference/settings.md#web).
