---
title: Tests
group: Going live
position: 600
description: Start your whole application in a test, call its routes, log in as anybody, and use a database that is empty each time.
---

Add `summer-test` to your `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-test</artifactId>
    <scope>test</scope>
</dependency>
```

A test with `@SummerTest` has the whole application:

```java Main.java
@App
@Use(ServerModule.class)
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```java Note.java
public record Note(long id, String text) {
}
```

```java Notes.java
@Component
public class Notes {
    private final List<Note> notes = new CopyOnWriteArrayList<>();

    public Note add(String text) {
        Note note = new Note(notes.size() + 1, text);
        notes.add(note);
        return note;
    }

    public List<Note> all() {
        return notes;
    }
}
```

```java NotesController.java
@Controller("/notes")
@RequiredArgsConstructor
public class NotesController {
    private final Notes notes;

    @Get
    List<Note> all() {
        return notes.all();
    }

    @Post
    Note add(Note body) {
        return notes.add(body.text());
    }
}
```

```java NotesTest.java
@SummerTest(Main.class)
class NotesTest {

    @Test
    void aNoteIsAdded(TestClient client, Notes notes) {
        Note added = client.post("/notes").json(new Note(0, "buy milk")).send().expect(200).json(Note.class);

        assertEquals("buy milk", added.text());
        assertEquals(1, notes.all().size());
    }

    @Test
    void theFirstTestLeavesNothingBehind(Notes notes) {
        assertEquals(0, notes.all().size());
    }
}
```

A test method takes what it needs: the `TestClient`, or any component. (A repository is only there if one of your components uses it.) Each one gets a new application, so that no test can disturb another.

No port is opened. The client calls the application directly, through everything a real request goes through as well: filters, security, JSON. For a real server add `server = true`.

## The client

| Method | Does |
|---|---|
| `get`, `post`, `put`, `patch`, `delete` | starts a request |
| `header(name, value)`, `cookie(name, value)` | adds one |
| `json(object)` | a body as JSON |
| `form(map)` | a body like that of a form |
| `body(type, bytes)` | any other body |
| `send()` | sends it |
| `expect(200)` | fails, and shows the answer, if the status is another one |
| `status()`, `header(name)`, `text()`, `body()`, `json(Type.class)` | what came back |

## As a user

You do not need to log in:

```java
client.asUser("7", "admin").get("/admin").send().expect(200);
client.asUser("7").get("/admin").send().expect(403);
client.get("/admin").send().expect(401);
```

The first value is the id, the others are roles.

## Other settings

```java
@SummerTest(value = Main.class, properties = {"shop.name=Test", "scheduler.manual=true"})
```

They win over all files. For many of them, make a profile: `application-test.properties` in `src/test/resources`, and `properties = "summer.profiles=test"`.

## With a database

H2 in memory needs no server and is empty for each test:

```properties application-test.properties
db.url=jdbc:h2:mem:test
db.schema=apply
```

It is not the same as PostgreSQL, though. If you use SQL that only your database knows, test with that one.

## Replace a part

You do not want to send real messages in a test. Two components with a condition do it:

```java Sender.java
public interface Sender {
    void send(String text);
}
```

```java RealSender.java
@Component
@When(property = "app.sender", is = "real")
public class RealSender implements Sender {

    @Override
    public void send(String text) {
        System.out.println("sending " + text);
    }
}
```

```java FakeSender.java
@Component
@When(property = "app.sender", is = "fake")
public class FakeSender implements Sender {
    private final List<String> sent = new CopyOnWriteArrayList<>();

    @Override
    public void send(String text) {
        sent.add(text);
    }

    public List<String> sent() {
        return sent;
    }
}
```

For [mail](../jobs/mail.md#while-you-develop) and for the [time of jobs](../jobs/jobs.md#in-a-test) that is built in.

## Without Summer

A class that takes what it needs in its constructor can be tested with `new`, and that is the quickest test there is:

```java
Notes notes = new Notes();
```
