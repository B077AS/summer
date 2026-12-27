---
title: Call other services
group: Web
position: 140
description: "An HTTP client for other people's APIs: requests, JSON, errors, time limits, tests, and OkHttp or Apache."
---

`summer-client` calls other services over HTTP. Add it to your `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-client</artifactId>
</dependency>
```

Then make one `Http` for each service:

```java Services.java
@Module
public class Services {

    @Provide
    static Http github() {
        return Http.to("https://api.github.com")
                .header("Accept", "application/vnd.github+json")
                .timeout(Duration.ofSeconds(10))
                .build();
    }
}
```

Then ask for it by its name:

```java Project.java
public record Project(String name, String description) {
}
```

```java Projects.java
@Component
@RequiredArgsConstructor
public class Projects {
    private final Http github;

    public Project find(String owner, String name) {
        return github.get("/repos/" + owner + "/" + name).send().json(Project.class);
    }

    public String search(String words) {
        return github.get("/search/repositories").query("q", words).query("per_page", 5).send().text();
    }
}
```

`send` waits for the answer. You are on a virtual thread, so that costs nearly nothing.

## The request

| Method | Effect |
|---|---|
| `get`, `head`, `post`, `put`, `patch`, `delete` | the start: the address below that of the service |
| `query(name, value)` | adds `?name=value`, written safely |
| `header(name, value)` | adds a header |
| `json(object)` | sends it as JSON |
| `body(bytes, type)` | sends anything else |
| `timeout(time)` | another time limit for this call |

## The answer

| Method | Gives |
|---|---|
| `json(Type.class)` | the body as an object. If the status is not 2xx, a `Reply.Failed` is thrown |
| `text()`, `body()` | the body as it is |
| `status()`, `ok()` | the status, and whether it is 2xx |
| `headers()` | the headers |

If a missing project is nothing special for you, look at the status first:

```java Lookup.java
@Component
@RequiredArgsConstructor
public class Lookup {
    private final Http github;

    public Optional<Project> find(String path) {
        Reply reply = github.get(path).send();
        if (reply.status() == 404) {
            return Optional.empty();
        }
        return Optional.of(reply.json(Project.class));
    }
}
```

## Limits

They are there from the start, so that a slow service cannot hold you up:

| Method of the builder | Default | Limits |
|---|---|---|
| `timeout` | 30 seconds | the whole call |
| `connectTimeout` | 5 seconds | the time to connect |
| `maxResponseBytes` | 10 MB | the size of an answer |

It does not follow redirects, keeps no cookies, and does not try again by itself. For work that has to be done in the end, use a [job](../jobs/jobs.md) with
`@Retry`.

## Certificates

`trust(keystore)` accepts a service whose certificate is signed by your own company. `identity(keystore, password)` shows a certificate of yours.

## Another library

The client of the JDK does the work. OkHttp and Apache HttpClient can do it instead, and your code stays the same.

For OkHttp, add it to your `pom.xml`:

```xml pom.xml
<dependency>
    <groupId>com.squareup.okhttp3</groupId>
    <artifactId>okhttp-jvm</artifactId>
    <version>5.5.1</version>
</dependency>
```

And one line to your [modules](../start/application.md#the-modules):

```java Modules.java
@Use({
        ServerModule.class,
        OkHttpTransport.class
})
public class Modules {
}
```

For Apache HttpClient, the line is `ApacheTransport.class`:

```xml pom.xml
<dependency>
    <groupId>org.apache.httpcomponents.client5</groupId>
    <artifactId>httpclient5</artifactId>
    <version>5.7</version>
</dependency>
```

To use one for a single service only, leave the line out of your modules, and say it where you make the `Http`:

```java Payments.java
@Module
public class Payments {

    @Provide
    static Http bank() {
        return Http.to("https://bank.example.com")
                .transport(new OkHttpTransport())
                .build();
    }
}
```

JSON is read and written by [the library of your application](json.md#what-changes-with-another-library). The `json77.*` settings do not count here, because another service has names of its own.

## Your own transport

What sends the requests is a `Transport`. Write a component that is a `Transport.Factory`, and every `Http` uses it. It can call any library, or stand in front of another transport. This
one writes each call to the log:

```java LoggedTransport.java
@Slf4j
@Component
public class LoggedTransport implements Transport.Factory {

    @Override
    public Transport create(Transport.Settings settings) {
        Transport real = new OkHttpTransport().create(settings);
        return new Transport() {

            @Override
            public Received exchange(Sent request) throws IOException, InterruptedException {
                Received answer = real.exchange(request);
                log.info("{} {} -> {}", request.method(), request.uri().getPath(), answer.status());
                return answer;
            }

            @Override
            public void close() {
                real.close();
            }
        };
    }
}
```

With `LoggedTransport` in your application, leave `OkHttpTransport.class` out of your modules, since there can be only one.

If you call a library directly, `exchange` has to keep what `Http` promises:

- it does not follow redirects, does not try again, and keeps no cookies;
- it ends within `request.timeout()`, the body included;
- it throws an `IOException` if the body is larger than `request.maxBytes()`;
- it uses the certificates in `settings.tls()` and `settings.trust()`, if they are not null.
