---
title: Configuration
group: Start
position: 40
description: Settings in application.properties, your own typed settings, profiles, secrets, and which value wins.
---

Settings are lines of `key=value` in `src/main/resources/application.properties`:

```properties
server.port=8080
app.title=My notes
app.page-size=20
```

## Read one setting

Put `@Config` on a `final` field. Lombok writes the constructor:

```java Titles.java
@Component
@RequiredArgsConstructor
public class Titles {
    @Config("app.title")
    private final String title;

    public String title() {
        return title;
    }
}
```

This needs two lines in `lombok.config`, which the project template has:

```properties
lombok.copyableAnnotations += io.github.b077as.summer.core.Config
lombok.copyableAnnotations += io.github.b077as.summer.core.Default
```

Without Lombok, write the constructor yourself and put `@Config` on its parameter:

```java Footer.java
@Component
public class Footer {
    private final String title;

    public Footer(@Config("app.title") String title) {
        this.title = title;
    }

    public String text() {
        return "This is " + title;
    }
}
```

A setting that is missing stops the start, with its name. If it may be missing, give it a value with `@Default`, or take an `Optional`:

```java Limits.java
@Component
@RequiredArgsConstructor
public class Limits {
    @Config("app.page-size")
    @Default("20")
    private final int pageSize;

    @Config("app.support")
    private final Optional<String> support;

    public int pageSize() {
        return pageSize;
    }

    public Optional<String> support() {
        return support;
    }
}
```

## Several together

Settings that belong together fit in a record. `@Config` gives the start of their names:

```java ShopConfig.java
@Config("shop")
public record ShopConfig(
        String name,
        @Default("20") int pageSize,
        @Default("30s") Duration timeout,
        Optional<String> phone,
        List<String> countries,
        Map<String, Integer> prices) {
}
```

```properties
shop.name=Beach shop
shop.page-size=50
shop.timeout=2m
shop.countries=it,de,fr
shop.prices.small=5
shop.prices.large=9
```

It is a component like any other: take `ShopConfig` in a constructor. `pageSize` in Java is `page-size` in the file; Summer ignores case, `-` and `_`.

A class with setters works as well as a record.

## Types

| Type | Written as |
|---|---|
| `String`, numbers | as they are |
| `boolean` | `true` or `false` |
| `Duration` | `500ms`, `30s`, `5m`, `2h`, `1d` |
| an enum | the name, in any case |
| `Path`, `URI`, `UUID` | as text |
| `List`, `Set` | `a,b,c`, or `key[0]=a` and `key[1]=b` |
| `Map` | one line for each: `key.name=value` |
| a record | its fields below the key |

All settings are checked before anything starts. If three are wrong, you see all three at once:

```text
2 configuration problem(s):
  - server.port: expected a whole number (application.properties)
  - shop.name: required, text
```

The message says where a value comes from, and never shows the value, since it could be a password. A line below a known name that nobody reads, such as
`shop.pagesise=50`, is most likely a typo: the log warns about it.

## Profiles

Values that are different on your computer and on the server go into a second file, named after a **profile**:

```properties application-dev.properties
app.title=My notes (test)
```

Switch it on with `summer.profiles=dev`. Its values win over those in `application.properties`. Several profiles are separated by commas, and the last one
wins.

```sh
java -jar my-app.jar --summer.profiles=dev
```

A component can depend on a profile too: [`@When(profile = "dev")`](components.md#only-under-a-condition).

## Which value wins

The same setting can come from several places. The first of these that has it wins:

1. the command line: `--server.port=9000`
2. a system property: `java -Dserver.port=9000 -jar my-app.jar`
3. an environment variable: `SERVER_PORT=9000`
4. `application-<profile>.properties`
5. `application.properties`

Files are looked for in three places. First in the folder `config` where you start the application, then in that folder itself, then inside the jar. So
one file next to the jar can change a setting on a server, and the jar stays as it is.

The name of an environment variable is that of the setting in capitals, with `_` for every dot and hyphen: `shop.page-size` is `SHOP_PAGE_SIZE`.

## Passwords and other secrets

Do not write them into a file that goes into Git. Two ways that work well:

**An environment variable.** Set `DB_PASSWORD` on the server, and there is nothing to write in a file.

**A file of its own.** Import it, and list it in `.gitignore`:

```properties
summer.config.import=optional:file:secrets.properties
```

`optional:` means that it may be missing. What is imported wins over the file that imports it. A path starts from where that file is, or from the folder where
you start the application if the file is inside the jar.

## Use one value in another

```properties
app.host=example.com
app.url=https://${app.host}
app.mail=${MAIL:nobody@example.com}
```

`${key}` is replaced by that setting, or by the environment variable of that name. After a colon stands the value to take if there is none.
