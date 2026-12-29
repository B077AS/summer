---
title: Core annotations
group: Reference
position: 910
description: Every annotation for components, modules, configuration, events and the life of an application.
---

These are in `summer-core`, which every application has. The guides explain them in context: [Components](../start/components.md),
[Configuration](../start/configuration.md), [How an application is built](../start/application.md).

## `@App`

Marks the application class. There is one, and `Summer.run(args)` in its `main` starts it.

**Goes on:** a class. **Values:** none.

```java NotesApp.java
@App
@Use(Modules.class)
public class NotesApp {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

## `@Use`

Takes something from a library: a module, a component or a settings class. A library does nothing until it is named here.

**Goes on:** the application class, or a class of its own that the application names.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | classes | required | what to take |

```java Modules.java
@Use({
        ServerModule.class
})
public class Modules {
}
```

## `@Component`

Makes one object of this class, for everybody who asks for it. What it needs, it takes in its constructor.

**Goes on:** a class. **Values:** none.

```java Greeter.java
@Component
@RequiredArgsConstructor
public class Greeter {
    private final Clock clock;

    public String greet(String name) {
        return "Hello " + name + ", it is " + LocalTime.now(clock);
    }
}
```

## `@Module`

A class whose methods make components, for types that are not yours.

**Goes on:** a class. **Values:** none.

## `@Provide`

A method that makes a component. The component has the name of the method.

**Goes on:** a method in a class with `@Module`.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `lazy` | boolean | `false` | make it when it is first needed, not at the start |
| `each` | boolean | `false` | make a new one for everybody who asks. Summer does not close these |

```java Factories.java
@Module
public class Factories {

    @Provide
    static Clock clock() {
        return Clock.systemUTC();
    }

    @Provide(lazy = true)
    static Random random() {
        return new Random();
    }

    @Provide(each = true)
    static StringBuilder buffer() {
        return new StringBuilder();
    }
}
```

## `@PerRequest`

One object for each web request, instead of one for all. Other components reach it through `Provider<T>`.

**Goes on:** a component, or a `@Provide` method. **Values:** none.

```java Trace.java
@Component
@PerRequest
public class Trace {
    private final String id = UUID.randomUUID().toString();

    public String id() {
        return id;
    }
}
```

## `@When`

The component only exists under a condition. If there are several, all of them have to be true.

**Goes on:** a component, or a `@Provide` method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `property` | text | none | a setting that has to be there, and not `false` |
| `is` | text | none | the value that `property` has to have |
| `profile` | text | none | a [profile](../start/configuration.md#profiles) that has to be on |
| `missing` | class | none | only if there is no other component of this type. Decided by the build |
| `classPresent` | text | none | only if this class is there. Decided by the build |

```java Senders.java
@Module
public class Senders {

    @Provide
    @When(property = "app.sender", is = "sms")
    static Sender sms() {
        return text -> System.out.println("sms: " + text);
    }

    @Provide
    @When(profile = "dev")
    static Sender console() {
        return System.out::println;
    }
}
```

```java Sender.java
public interface Sender {
    void send(String text);
}
```

## `@Order`

The place among several: in a `List` of components, among listeners, among filters. Lower numbers come first. Without it, the number is 0.

**Goes on:** a component, a `@Provide` method, or an `@On` method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | number | required | the place |

```java First.java
@Component
@Order(-10)
public class First implements Sender {

    @Override
    public void send(String text) {
        System.out.println("first: " + text);
    }
}
```

## `@PostInit`

Gets a component ready. It is called once, when all components exist, so it can use everything the constructor was given. What the constructor
takes has had its own `@PostInit` before.

Use it for what a constructor should not do: opening a file or a connection, starting a thread, checking that something is as it should be.
Requests cannot arrive yet: the web server opens its port, and the jobs start, only after every `@PostInit`. For what needs a running
application, listen to [`Started`](../start/components.md#when-everything-has-started).

**Goes on:** a method without parameters. It may not be private, and must be public if it is in another package than your application.
It may throw: then the application does not start. **Values:** none.

```java Exports.java
@Component
public class Exports {
    private final Path folder = Path.of("exports");

    @PostInit
    void prepare() throws IOException {
        Files.createDirectories(folder);
    }
}
```

## `@PreDispose`

Cleans up before a component is thrown away. It is called once, when the application stops. What was built last goes first, so what a
component took in its constructor is still there.

**Goes on:** a method without parameters, as visible as for `@PostInit`. If it throws, that goes to the log and the others are still called.
**Values:** none.

```java Feed.java
@Component
public class Feed {
    private Thread reader;

    @PostInit
    void open() {
        reader = Thread.ofVirtual().start(() -> System.out.println("reading"));
    }

    @PreDispose
    void close() {
        if (reader != null) {
            reader.interrupt();
        }
    }
}
```

- It may be called although `@PostInit` was not, when the start failed or the application was stopped while starting. That is why `close`
  above looks whether there is a reader.
- A component that is `AutoCloseable` needs no `@PreDispose`: `close()` is called. With a `@PreDispose`, only that is called.
- On a [`@PerRequest`](#perrequest) component it is called when the request ends. There is no `@PostInit` there: use the constructor.
- A component from `@Provide(lazy = true)` has its `@PostInit` when it is first used, and none of the two if it never is.

## `@On`

Listens to an event. The parameter says which. Send one with `events.publish(...)`, from `@PostInit` or later, not from a constructor.
Summer publishes one itself: [`Started`](../start/components.md#when-everything-has-started), when the application is up.

**Goes on:** a method of a component, with one parameter.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `async` | boolean | `false` | run on a thread of its own. The sender does not wait, and an exception goes to the log |

```java Listener.java
@Component
public class Listener {

    @On
    void now(String event) {
        System.out.println("the sender waits for this");
    }

    @On(async = true)
    void later(String event) {
        System.out.println("nobody waits for this");
    }
}
```

## `@Shared`

An event that happens on every server of the application, not only on the one that publishes it.

**Goes on:** the class or record of an event.

**Values:** none

```java PriceChanged.java
@Shared
public record PriceChanged(long product, int cents) {
}
```

```java Prices.java
@Component
@RequiredArgsConstructor
public class Prices {
    private final Events events;
    private final Map<Long, Integer> known = new ConcurrentHashMap<>();

    void change(long product, int cents) {
        events.publish(new PriceChanged(product, cents));
    }

    // runs on every server
    @On
    void changed(PriceChanged event) {
        known.put(event.product(), event.cents());
    }
}
```

It needs [`events.store=database`](settings.md#events) or `redis`. Without it, the event stays on this server.

- **The other servers get a copy**, made from JSON. A field with `@JsonIgnore` is missing in it.
- **In a transaction** (`@Tx`) it happens once that has committed, here too. If it is rolled back, it never happened.
- **A listener runs on each server.** What may happen only once, such as sending a mail, does not belong there: do it where you publish, or in a [job](../jobs/jobs.md).
- **Do not publish a shared event from a listener of another one.** Every server would, and all would get it several times. The log warns you.
- **An event comes at most once.** A server that is down misses it. So do the others if the database or Redis does not answer for longer than a minute.
- **The events of one server arrive in their order**, one after the other. A listener that takes long holds up the next one: give it `async = true` if the order does not matter.
- **It is small:** at most 65,536 characters of JSON. Share the id of a large thing, not the thing.

It does not compile on an interface, an abstract or a generic class, or if no `@On` method takes the event.

## `@Cached`

Keeps what a method returns, and gives it to the next caller with the same arguments. The guide: [Caching](../data/caching.md).

**Goes on:** a method of a component that returns something.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | a time, such as `30s`, `10m`, `1d` | required | how long it is good for, up to ten years |
| `max` | number | `10000` | for how many different arguments, in the memory of each server |

```java Rates.java
@Component
public class Rates {

    @Cached("1h")
    public double rate(String currency) {
        // imagine that this asks a slow service
        return currency.equals("EUR") ? 1 : 1.1;
    }

    @Forgets(value = "rate", all = true)
    public void reload() {
    }
}
```

- **All callers get the same object.** Return a record or a list that nobody changes.
- **Nothing is kept** of an exception, of `null` and of an empty `Optional`.
- **In a `@Tx` that can write**, the method always runs.
- **Parameters** are texts, numbers, booleans, enums, UUIDs, dates, and lists of these.
- `Auth.user()`, and all else that depends on who is asking, throws in it.

It does not compile on a `private`, `static`, `final` or generic method, in a `final` class or a record, together with `@Tx` or `@Forgets`, or if two such methods of a class have the same name.

[`cache.store`](settings.md#cache) says where it is kept.

## `@Forgets`

After this method, what `@Cached` methods of the same class returned is loaded again. In a transaction: once it has ended, before the listeners of its events run.

**Goes on:** a method of a component. It can be there several times.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | texts | required | the names of the `@Cached` methods |
| `all` | boolean | `false` | forgets all their results, not only the one for the arguments |

Each parameter of the `@Cached` method is looked for by its name among those of this one, and then inside them. For `product(long id)`, both `rename(long id, ...)` and `save(Product product)` say
which `id`.

It forgets after an exception too: something may have changed before it. It does not compile if there is no such method, or if the arguments cannot be found.

## `@Config`

Reads settings. On a parameter or field it is one setting; on a class it is all that begin with a name.

**Goes on:** a record or class, a constructor parameter, a parameter of a `@Provide` method, or a `final` field with Lombok.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the name of the setting, or the start of the names |

## `@Default`

The value of a setting that is not there, written as in the file.

**Goes on:** the same parameters and fields as `@Config`, and those of a class with `@Config`. On a field of a [table](data-annotations.md#table) it is the
value in the database.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the value |

```java Shop.java
@Config("shop")
public record Shop(String name, @Default("20") int pageSize, @Default("30s") Duration timeout) {
}
```

```java Titles.java
@Component
@RequiredArgsConstructor
public class Titles {
    @Config("app.title")
    @Default("My notes")
    private final String title;

    public String title() {
        return title;
    }
}
```
