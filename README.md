<h1 align="center">
  <img src=".github/icon.svg" alt="Summer icon" width="99"><br>
  Summer
</h1>

<h3 align="center">
  Web applications in plain Java.<br>
  Small, fast and secure.
</h3>

<p align="center">
  Routes, database, login, web pages, scheduled jobs and mail, in one framework.<br>
  You write simple code, and ship a single jar.
</p>

<p align="center">
  <img alt="Java 25" src="https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white">
  <img alt="Maven" src="https://img.shields.io/badge/Maven-3.9%2B-C71A36?logo=apachemaven&logoColor=white">
  <img alt="HTTP/1.1, HTTP/2, WebSocket" src="https://img.shields.io/badge/HTTP%2F1.1%20%7C%20HTTP%2F2%20%7C%20WebSocket-one%20port-E3242B">
  <img alt="Dependency injection at compile time" src="https://img.shields.io/badge/dependency%20injection-compile%20time-5382A1">
  <img alt="GraalVM native image" src="https://img.shields.io/badge/GraalVM-native%20image-1E6E8C">
  <img alt="Windows and Linux" src="https://img.shields.io/badge/Windows%20%7C%20Linux-tested-4CAF50">
  <a href="LICENSE"><img alt="License: Apache 2.0" src="https://img.shields.io/badge/License-Apache%202.0-blue"></a>
  <img alt="Status: early" src="https://img.shields.io/badge/status-early-E8A200">
</p>

---

```java
@App
@Use(Modules.class)
public class NotesApp {
    void main(String[] args) {
        Summer.run(args);
    }
}

@Use({
        ServerModule.class,
        Database.class
})
public class Modules {
}

@Table("notes")
public record Note(@Id long id, String text) {
}

public interface Notes extends Repo<Note, Long> {
}

public record NewNote(@Length(min = 1, max = 500) String text) {
}

@Controller("/notes")
@RequiredArgsConstructor
public class NotesController {
    private final Notes notes;

    @Get
    public List<Note> all() {
        return notes.all();
    }

    @Get("/{id}")
    public Note one(long id) {
        return notes.find(id).orElseThrow(() -> new NotFound("no note " + id));
    }

    @Post
    public Note add(NewNote body) {
        return notes.save(new Note(0, body.text()));
    }
}
```

With `db.url` set, that is a complete JSON API with a database: validated input, a connection pool, and errors as proper HTTP answers.

## Why Summer

- **The build finds mistakes.** A missing component, a dependency cycle, two equal routes or a broken template does not compile, and
  the error points at your line.
- **No magic at run time.** The wiring is plain Java that you can open, read and debug.
- **Simple code that scales.** Every request runs on a virtual thread, so you write ordinary blocking code.
- **Secure by default.** Every limit and timeout of the server is finite, malformed requests are refused rather than repaired, and passwords use argon2id.
- **Few dependencies.** The HTTP server and the core need only the JDK.
- **One jar.** `mvn package` makes a single file for `java -jar`.

## How fast

The same small application on six servers, each with 2 CPUs and 1 GB:

<p align="center">
  <img src=".github/benchmarks.svg" alt="JSON: Summer 100,000 requests per second, Netty 94,000, Quarkus 83,000, Go 58,000, Tomcat 44,000, Spring Boot 32,000. One row from PostgreSQL: Quarkus 23,000, Go 21,000, Summer 20,000, Tomcat 18,000, Spring Boot 15,000. Start: Go 18 ms, Summer 553, Netty 558, Tomcat 1,086, Quarkus 1,152, Spring Boot 2,619. Memory with 10,000 connections: Summer 88 MB, Netty 134, Quarkus 173, Go 202, Tomcat 283, Spring Boot 351.">
</p>

Linux containers on a Ryzen 5 5600, median of three rounds. Rounds differ by 15% and more, so Summer and Netty are about level. These requests do nearly nothing: the more your own
code does, the smaller the difference. [The code, all results and how to repeat them](benchmarks/README.md)

## Try it

You need JDK 25 and Maven 3.9+. Summer is not on Maven Central yet, so build it first:

```
mvn install -DskipTests
mvn -pl summer-sample summer:dev
```

Open <http://localhost:8080/board> for a page and <http://localhost:8080/docs> for the API. Save a file, and it reloads.

**Your own project:**

```
mvn archetype:generate -B -DarchetypeGroupId=io.github.b077as.summer -DarchetypeArtifactId=summer-archetype \
    -DarchetypeVersion=0.1.0-SNAPSHOT -DgroupId=com.example -DartifactId=my-app
cd my-app
mvn summer:dev         # run it, with live reload
mvn package            # target/my-app.jar
```

## Modules

Take what you need, and switch it on in your `Modules` class, one per line.

| Module | What |
|---|---|
| `summer-starter` | Server, routes, JSON and logging: where an application begins |
| `summer-data` | SQL repositories, transactions, schema changes, connection pool. PostgreSQL, MySQL, MariaDB, SQLite, H2 |
| `summer-security` | Form login, sessions, JWT, OpenID Connect, API keys, second factor, rate limits |
| `summer-pages` | HTML templates checked by the build, with htmx |
| `summer-scheduler` | `@Every("10m")`, `@Daily("03:00")` and one-off jobs, also across several servers |
| `summer-openapi` | API description from your code and its comments, with Swagger UI |
| `summer-monitor` | `/health` for load balancers, `/metrics` for Prometheus, and your own checks and numbers |
| `summer-mail` | Mail over SMTP, signed and queued |
| `summer-client` | Calling other services |
| `summer-test` | `@SummerTest` and a test client |
| `summer-http` | The HTTP server on its own, without the framework |

[`summer-sample`](summer-sample) is a small application that uses several of them.

## License

[Apache License 2.0](LICENSE)
