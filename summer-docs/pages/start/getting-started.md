---
title: Getting started
group: Start
position: 10
description: Create a project, run it, and write a small JSON API with a test. It takes about ten minutes.
---

## What you need

- **JDK 25**
- **Maven 3.9** or later

## Create a project

Go to the folder where your projects are, and run this on one line:

```sh
mvn archetype:generate -B -DarchetypeGroupId=io.github.b077as.summer -DarchetypeArtifactId=summer-archetype -DarchetypeVersion=0.2.0 -DgroupId=com.example -DartifactId=my-app
```

> [!NOTE]
> In PowerShell, put quotes around every part that begins with `-D`: `"-DgroupId=com.example"`.

You get a folder `my-app` with these files:

| File | What it is |
|---|---|
| `pom.xml` | The Maven project. Its parent `summer-app` brings Java 25, the versions and the plugins |
| `App.java` | The application. It starts here |
| `Modules.java` | What you take from Summer, one per line |
| `HelloController.java` | A first route |
| `application.properties` | The settings |
| `AppTest.java` | A test that starts the application |

### Or write the pom.xml yourself

This is all of it:

```xml pom.xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <parent>
        <groupId>io.github.b077as.summer</groupId>
        <artifactId>summer-app</artifactId>
        <version>0.2.0</version>
        <relativePath/>
    </parent>

    <groupId>com.example</groupId>
    <artifactId>my-app</artifactId>
    <version>1.0.0</version>

    <dependencies>
        <dependency>
            <groupId>io.github.b077as.summer</groupId>
            <artifactId>summer-starter</artifactId>
        </dependency>
        <dependency>
            <groupId>org.projectlombok</groupId>
            <artifactId>lombok</artifactId>
        </dependency>
        <dependency>
            <groupId>org.junit.jupiter</groupId>
            <artifactId>junit-jupiter</artifactId>
        </dependency>
    </dependencies>
</project>
```

The parent knows the versions of all modules, so a dependency on another one, such as `summer-data`, needs no `<version>`. If you have a parent of your own, see
[The parent](../live/packaging.md#the-parent).

## Run it

```sh
cd my-app
mvn summer:dev
```

Open <http://localhost:8080/hello/Ada>. It says `Hello, Ada!`.

Leave it running. When you save a file, Summer builds and starts the application again. If your change does not compile, the old
version keeps running and the error is in the terminal.

## Write an API

Let's keep some notes. First, two records: what a note is, and what somebody sends to add one.

```java Note.java
public record Note(long id, String text) {
}
```

```java NewNote.java
import io.github.b077as.summer.web.Length;

public record NewNote(@Length(min = 1, max = 500) String text) {
}
```

`@Length` is a rule. Summer checks it before your code runs.

Now the routes. This keeps the notes in memory, to have something to look at quickly:

```java NotesController.java
@Controller("/notes")
public class NotesController {
    private final List<Note> notes = new CopyOnWriteArrayList<>();
    private final AtomicLong lastId = new AtomicLong();

    @Get
    public List<Note> all() {
        return notes;
    }

    @Get("/{id}")
    public Note one(long id) {
        return notes.stream()
                .filter(note -> note.id() == id)
                .findFirst()
                .orElseThrow(() -> new NotFound("there is no note " + id));
    }

    @Post
    public Note add(NewNote body) {
        Note note = new Note(lastId.incrementAndGet(), body.text());
        notes.add(note);
        return note;
    }
}
```

There is nothing to register. The build finds the controller, and writes the code that calls it.

## Try it

Add a note, and read it again:

```sh
curl -X POST http://localhost:8080/notes -H "Content-Type: application/json" -d '{"text":"Buy milk"}'
curl http://localhost:8080/notes
```

```json The answers
{"id":1,"text":"Buy milk"}
[{"id":1,"text":"Buy milk"}]
```

> [!NOTE]
> In PowerShell, the first line is
> `Invoke-RestMethod -Method Post http://localhost:8080/notes -ContentType application/json -Body '{"text":"Buy milk"}'`

Now some mistakes. Ask for a note that is not there, and add one without text:

```sh
curl http://localhost:8080/notes/9
curl -X POST http://localhost:8080/notes -H "Content-Type: application/json" -d '{"text":""}'
```

```json The answers
{"status":404,"detail":"there is no note 9"}
{"status":400,"detail":"validation failed","errors":[{"field":"text","message":"at least 1 characters"}]}
```

You wrote no code for the second one: that is `@Length` at work.

## Test it

Add `summer-test` to the dependencies in your `pom.xml`:

```xml pom.xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-test</artifactId>
    <scope>test</scope>
</dependency>
```

Then write a test. `@SummerTest` starts your application, and gives you a client that talks to it without using the network:

```java NotesTest.java
@SummerTest(App.class)
class NotesTest {

    @Test
    void aNoteCanBeAddedAndRead(TestClient client) {
        Note added = client.post("/notes").json(new NewNote("Buy milk")).send().expect(200).json(Note.class);

        Note read = client.get("/notes/" + added.id()).send().expect(200).json(Note.class);

        assertEquals("Buy milk", read.text());
    }
}
```

The class it names is the one from the new project:

```java App.java
@io.github.b077as.summer.core.App
@Use(Modules.class)
public class App {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```java Modules.java
@Use({
        ServerModule.class
})
public class Modules {
}
```

`mvn test` runs it.

## Build it

```sh
mvn package
java -jar target/my-app.jar
```

`target/my-app.jar` is the whole application in one file. A server needs Java 25 and this file, nothing else.

Settings can be changed from outside, for example the port:

```sh
java -jar target/my-app.jar --server.port=9000
```

## What to read next

- [How an application is built](application.md) explains `App`, `Modules` and what happens in between.
- [Routes](../web/routes.md) shows everything a route can take and answer.
- [Configuration](configuration.md) is about `application.properties`.
- [HTML pages](../pages/templates.md), [Tables and queries](../data/tables-and-queries.md), [Login](../security/login.md) and [Jobs](../jobs/jobs.md) add one part each.
- [Build and run](../live/packaging.md) has live reload, and the one jar for your server.
