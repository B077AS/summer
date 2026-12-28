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
        photo.saveTo(FOLDER.resolve(name));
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

| Method | Gives |
|---|---|
| `saveTo(path)` | writes it to a new file. If there is one already, it is left alone and you get a `FileAlreadyExistsException` |
| `stream()` | the content piece by piece. Close it when you are done |
| `bytes()` | all of the content at once, in memory |
| `size()` | how many bytes |
| `filename()`, `contentType()` | what the client says about it |

### Large files

A request may be 1 MB large. A route that needs more says how much, with `@MaxBody`:

```java VideosController.java
@Controller("/videos")
public class VideosController {
    private static final Path FOLDER = Path.of("videos");

    @Post
    @MaxBody("2GB")
    String add(Upload video) throws IOException {
        String name = UUID.randomUUID() + ".mp4";
        Files.createDirectories(FOLDER);
        video.saveTo(FOLDER.resolve(name));
        return name;
    }
}
```

Such a file never is in memory. It goes to a temporary file while it arrives, and `saveTo` only moves that one. When your method returns, what you did not save is
deleted. Who may call the route is checked before: a stranger is refused without sending 2 GB first.

The text fields of such a form may have 1 MB together, whatever `@MaxBody` says. Only files may be large.

The temporary files are where your system has them. If `videos` is on another disk, put them there too, or each file is copied once more:

```properties
web.upload.dir=/data/uploads
```

All of them together may take 10 GB, or what `web.upload.max-total` says. Whoever comes on top gets a 503 and can try again.

### Without a form

A program that sends just the file, as `curl -T` does, needs no form. Take the body as an `InputStream` and read it while it arrives:

```java BackupsController.java
@Controller("/backups")
public class BackupsController {

    @Put("/{day}")
    @MaxBody("50GB")
    long save(LocalDate day, InputStream body) throws IOException {
        return Files.copy(body, Path.of("backup-" + day + ".zip"));
    }
}
```

If the client is gone in the middle, reading throws an `IOException`. Then the file is there, but not all of it: delete it, or write to another name first.

> [!NOTE]
> `server.body-timeout` counts only while the client keeps you waiting: it has to send at least 64 KB in that time, 30 seconds. A large file may take hours.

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

Or only for some folders, with `web.static.immutable=/assets/**`. Text files are sent compressed. A front end made with React or Vue has a [page of its own](react-and-vue.md).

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
