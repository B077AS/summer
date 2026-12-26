---
title: Test annotations
group: Reference
position: 980
description: The annotation that starts your application in a test, with its values and examples.
---

It is in `summer-test`. Add that to your `pom.xml` with `<scope>test</scope>`. The guide is [Tests](../live/testing.md).

## `@SummerTest`

Starts the application for each test method, and closes it afterwards. A test method can take a `TestClient`, the `Container`, or any component.

**Goes on:** a test class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | class | required | the class with `@App` |
| `properties` | texts | none | settings for the test: `key=value`. They win over all others |
| `server` | boolean | `false` | use a real server on a free port. Without it, the client calls the application directly, which is quicker |

```java HelloApp.java
@App
@Use(ServerModule.class)
public class HelloApp {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```java HelloController.java
@Controller("/hello")
public class HelloController {
    private final String greeting;

    public HelloController(@Config("app.greeting") String greeting) {
        this.greeting = greeting;
    }

    @Get
    String hello() {
        return greeting;
    }
}
```

```java HelloTest.java
@SummerTest(value = HelloApp.class, properties = "app.greeting=Good morning")
class HelloTest {

    @Test
    void itGreets(TestClient client) {
        String answer = client.get("/hello").send().expect(200).text();

        assertEquals("Good morning", answer);
    }
}
```

```java RealServerTest.java
@SummerTest(value = HelloApp.class, properties = "app.greeting=Hi", server = true)
class RealServerTest {

    @Test
    void itGreetsOverTheNetwork(TestClient client, HelloController hello) {
        assertEquals(hello.hello(), client.get("/hello").send().expect(200).text());
    }
}
```
