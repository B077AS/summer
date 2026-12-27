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
  <a href="https://central.sonatype.com/artifact/io.github.b077as.summer/summer-starter"><img alt="Maven Central" src="https://img.shields.io/maven-central/v/io.github.b077as.summer/summer-starter?label=Maven%20Central&color=E3242B"></a>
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

- **Typos stop the build.** Misspell a field in a template, forget a component or write the same route twice, and `mvn package` fails
  with the file and the line.
- **You can read what it generates.** The code that connects your classes is in `target/generated-sources`. It is ordinary Java, and a
  breakpoint works there.
- **No reactive types.** Each request has its own virtual thread. Ask the database, wait for the answer and return it.
- **A new route is closed.** With the security module, every route needs a login until you open it. Forget that, and strangers still stay out.
- **Three libraries.** The starter brings json77, SLF4J and Logback. The HTTP server, the connection pool and the scheduler are Summer's own.
- **One small file.** The smallest project is a jar of 2 MB, and [Summer's website](https://summer.williamsolari.com) is one of 8 MB. Copy it to a
  server with Java 25 and start it.

## How fast

The same small application on six servers, each with 2 CPUs and 1 GB:

<p align="center">
  <img src=".github/benchmarks.svg" alt="JSON: Summer 100,000 requests per second, Netty 94,000, Quarkus 83,000, Go 58,000, Tomcat 44,000, Spring Boot 32,000. One row from PostgreSQL: Quarkus 23,000, Go 21,000, Summer 20,000, Tomcat 18,000, Spring Boot 15,000. Start: Go 18 ms, Summer 553, Netty 558, Tomcat 1,086, Quarkus 1,152, Spring Boot 2,619. Memory with 10,000 connections: Summer 88 MB, Netty 134, Quarkus 173, Go 202, Tomcat 283, Spring Boot 351.">
</p>

Linux containers on a Ryzen 5 5600, median of three rounds. Rounds differ by 15% and more, so Summer and Netty are about level. These requests do nearly nothing: the more your own
code does, the smaller the difference. [The code, all results and how to repeat them](benchmarks/README.md)

## Get it

You need JDK 25 and Maven 3.9+. This makes a new project and runs it:

```
mvn archetype:generate -B -DarchetypeGroupId=io.github.b077as.summer -DarchetypeArtifactId=summer-archetype \
    -DarchetypeVersion=0.1.0 -DgroupId=com.example -DartifactId=my-app
cd my-app
mvn summer:dev         # run it, with live reload
mvn package            # target/my-app.jar
```

Or write the `pom.xml` yourself:

```xml
<parent>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-app</artifactId>
    <version>0.1.0</version>
    <relativePath/>
</parent>

<dependencies>
    <dependency>
        <groupId>io.github.b077as.summer</groupId>
        <artifactId>summer-starter</artifactId>
    </dependency>
    <dependency>
        <groupId>org.projectlombok</groupId>
        <artifactId>lombok</artifactId>
    </dependency>
</dependencies>
```

The parent sets Java 25, the versions and the plugins, so the other modules need no version. [With a parent of your own](https://summer.williamsolari.com/docs/packaging)
you import `summer-bom` instead.

**The sample,** from this repository:

```
mvn install -DskipTests
mvn -pl summer-sample summer:dev
```

Open <http://localhost:8080/board> for a page and <http://localhost:8080/docs> for the API. Save a file, and it reloads.

## Modules

Take what you need, and switch it on in your `Modules` class, one per line.

| Module | What |
|---|---|
| `summer-starter` | Server, routes, JSON and logging: where an application begins |
| `summer-data` | SQL repositories, transactions, schema changes, connection pool. PostgreSQL, MySQL, MariaDB, SQLite, H2 |
| `summer-redis` | Redis and Valkey: values, counters, rankings and locks for several servers, and a place for sessions, caches and events |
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
