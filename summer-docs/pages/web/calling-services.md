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

The client of the JDK does the work. To use OkHttp or Apache HttpClient, add that library to your `pom.xml` and one line to your modules:

```java
@Use(OkHttpTransport.class)
```

It is `ApacheTransport.class` for the other. Your code stays the same.
