---
title: JSON
group: Web
position: 105
description: "How objects become JSON: names, what is left out, own settings, and Jackson, Gson or a library of your choice."
---

What a route returns is written as JSON, and a body is read from JSON. [json77](https://github.com/B077AS/json77) does that. It comes with the starter, and there is nothing
to set up: records, classes, lists, maps, enums, `Optional` and dates just work.

## Names, and what is left out

For the whole application, that is a [setting](../reference/settings.md#json):

```properties
json77.naming=snake-case
json77.include=non-null
```

Now `firstName` is `first_name`, and fields that are null are not written.

For one class or one field, it is an annotation:

```java Customer.java
import io.github.b077as.json.annotation.JsonIgnore;
import io.github.b077as.json.annotation.JsonProperty;
import io.github.b077as.json.annotation.JsonSecret;

public record Customer(
        long id,
        @JsonProperty("full_name") String name,
        @JsonIgnore String notes,
        @JsonSecret(keepLast = 4) String card) {
}
```

```json The answer
{"id":7,"full_name":"Ada","card":"******1234"}
```

Classes that have annotations from Jackson or Gson already can keep them. json77 reads those too, such as Jackson's `@JsonProperty` and Gson's `@SerializedName`.

> [!TIP]
> Give your API records of its own, and do not return the rows of your tables. Then a new column does not show up in an answer by accident.

## Set it up in code

Not everything is a setting. For a type of your own, for example, make the `Json77` yourself:

```java Money.java
public record Money(long cents) {

    public static Money parse(String text) {
        return new Money(new BigDecimal(text).movePointRight(2).longValueExact());
    }

    @Override
    public String toString() {
        return BigDecimal.valueOf(cents, 2).toString();
    }
}
```

```java JsonSetup.java
import io.github.b077as.json.Json77;
import io.github.b077as.json.bind.JsonAdapter;

@Module
public class JsonSetup {

    @Provide
    static Json77 json() {
        return Json77.builder()
                .adapter(Money.class, JsonAdapter.asString(Money::toString, Money::parse))
                .build();
    }
}
```

The build finds this class by itself. The `json77.*` settings have no effect then: what you build is what counts.

## Jackson

Add it to your `pom.xml`:

```xml pom.xml
<dependency>
    <groupId>tools.jackson.core</groupId>
    <artifactId>jackson-databind</artifactId>
    <version>3.3.1</version>
</dependency>
```

And one line to your [modules](../start/application.md#the-modules):

```java Modules.java
import io.github.b077as.summer.jackson.JacksonCodec;

@Use({
        ServerModule.class,
        JacksonCodec.class
})
public class Modules {
}
```

This is Jackson 3. For Jackson 2, [write a codec](#any-other-library).

To set it up, provide an `ObjectMapper`:

```java JacksonSetup.java
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.json.JsonMapper;

@Module
public class JacksonSetup {

    @Provide
    static ObjectMapper mapper() {
        JsonFactory strict = JsonFactory.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
        return JsonMapper.builder(strict)
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .build();
    }
}
```

`STRICT_DUPLICATE_DETECTION` refuses a body that has the same field twice. Without a mapper of your own it is on. In your own, you have to say it.

## Gson

```xml pom.xml
<dependency>
    <groupId>com.google.code.gson</groupId>
    <artifactId>gson</artifactId>
    <version>2.15.0</version>
</dependency>
```

The line for your modules is `GsonCodec.class`, from `io.github.b077as.summer.gson`. To set it up, provide a `Gson`. Dates and `Optional` are known to the `Gson` that Summer makes. One of
your own needs a `TypeAdapter` for each of them, and gives a record `null` for an `Optional` that is not in the body.

## What changes with another library

- It is used for routes, WebSockets, STOMP and the [HTTP client](calling-services.md).
- The `json77.*` settings and the annotations of json77 have no effect on it. Use those of your library.
- The [API description](api-description.md) knows the names that json77 gives, not those of another library.
- Columns with [`@Json`](../reference/data-annotations.md#json), the data of [jobs](../jobs/jobs.md), login tokens and `TestClient` stay with json77.

## Any other library

Write a component that is a `JsonCodec`. It has two methods. This one is for Jackson 2:

```java Jackson2Codec.java
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Type;

@Component
public class Jackson2Codec implements JsonCodec {
    private final ObjectMapper mapper = new ObjectMapper()
            .findAndRegisterModules()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .addMixIn(PasswordHolder.class, WithoutHash.class);

    @JsonIgnoreProperties("passwordHash")
    private interface WithoutHash {
    }

    @Override
    public byte[] write(Object value) {
        try {
            return mapper.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("this cannot be written as JSON", e);
        }
    }

    @Override
    public Object read(byte[] json, Type type) {
        Object value;
        try {
            value = mapper.readValue(json, mapper.constructType(type));
        } catch (IOException e) {
            throw new BadRequest("invalid JSON body");
        }
        if (value == null) {
            throw new BadRequest("a JSON body is required");
        }
        return value;
    }
}
```

There is nothing to register: as a component of your application, it takes the place of json77.

Three things are up to you now:

- **A wrong body is a `BadRequest`.** Any other exception becomes a 500. Do not put the message of the library into it, since that can name your classes.
- **Refuse a field that is there twice**, if your library can do that.
- **Keep password hashes out.** A class that is a `User` of `summer-security` has a `passwordHash`. json77, `JacksonCodec` and `GsonCodec` never write it. Your codec does, unless you tell it not
  to, as `WithoutHash` does here.
