# Summer

A web framework for Java 25: its own HTTP engine (HTTP/1.1, HTTP/2, TLS, mTLS and WebSocket on one port),
dependency injection and routing written at compile time, virtual threads for your code, Lombok-friendly, modular.

```java
@App @Use(ServerModule.class)
public class NotesApp {
    void main(String[] args) { Summer.run(args); }
}

@Controller("/notes")
@RequiredArgsConstructor
public class NotesController {
    private final NotesService notes;

    @Get           public List<Note> list(Optional<String> search) { return notes.search(search.orElse("")); }   // ?search=
    @Post          public Note add(NewNote body) { return notes.add(body.text()); }                              // JSON
    @Get("/{id}")  public Note one(long id) { return notes.find(id).orElseThrow(() -> new NoteNotFound(id)); }
}
```

A missing component, a dependency cycle, two equal routes or a wrong setting type fail the build, with the place in your source.

## Status

**0.1.0-SNAPSHOT: everything in the table below is built and tested on Windows and Linux. It is not released.** Nothing is on Maven Central, names
may still change, and nobody outside has reviewed the security. Not tested: IntelliJ's own build. Not built yet: health and
metrics endpoints, a cache annotation.

## Try it

JDK 25 and Maven 3.9 or later.

```
mvn install                                          # all modules and tests; a warning fails the build
mvn -pl summer-sample summer:dev                     # the sample, reloaded when a file is saved
```

Then <http://localhost:8080/board> is a page, <http://localhost:8080/docs> the API, and:

```
curl --json '{"text":"buy milk"}' localhost:8080/notes
curl localhost:8080/notes
```

A new project, after `mvn install`:

```
mvn archetype:generate -B -DarchetypeGroupId=io.github.b077as.summer -DarchetypeArtifactId=summer-archetype \
    -DarchetypeVersion=0.1.0-SNAPSHOT -DgroupId=com.example -DartifactId=my-app
cd my-app
mvn summer:dev                                       # runs it, and again after every change
mvn package                                          # target/my-app.jar, with everything in it: java -jar my-app.jar
```

Its `pom.xml` names `summer-app` as its parent and its dependencies, and nothing else.

## Modules

An application takes what it needs; a library module is switched on with `@Use`.

| Module | What it does |
|---|---|
| `summer-http` | The HTTP engine, usable alone. JDK only |
| `summer-core` | Components, configuration, lifecycle, events. JDK only |
| `summer-processor` | The annotation processor that writes the wiring, routes, entities and pages as plain Java |
| `summer-web` | Controllers, validation, forms, uploads, static files, server-sent events, WebSocket messages, STOMP. json77, or Jackson or Gson |
| `summer-starter` | Server and logging for an application |
| `summer-security` | Sessions, form login, JWT, OpenID Connect, API keys, client certificates, TOTP, rate limits, argon2id |
| `summer-data` | Connection pool, repositories with SQL, entities, transactions, schema changes. PostgreSQL, MySQL, MariaDB, SQLite, H2 |
| `summer-scheduler` | Repeating and one-off jobs, in memory or shared by several instances through the database |
| `summer-pages` | HTML templates checked by the build, with htmx |
| `summer-openapi` | The API description from your code and its comments, and Swagger UI |
| `summer-mail` | SMTP, DKIM, an outbox |
| `summer-client` | Outbound HTTP on the JDK's client, OkHttp or Apache |
| `summer-test` | `@SummerTest` and a client that needs no socket |
| `summer-app`, `summer-maven-plugin` | The parent of an application's `pom.xml`; one runnable jar and live reload |
| `summer-bom`, `summer-archetype`, `summer-sample` | Versions, a new project, the example |

## More

- `summer-sample/` is the place to start reading.
- GraalVM native images work from the class path; `bash .github/native/check.sh` builds two in Docker and calls them.
