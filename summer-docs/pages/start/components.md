---
title: Components
group: Start
position: 30
description: How your classes find each other, how they start and stop, and how they tell each other that something happened.
---

A **component** is an object that Summer creates once, and gives to every class that asks for it.

## Make one

Put `@Component` on the class. What it needs, it takes in its constructor:

```java NotesService.java
@Component
@RequiredArgsConstructor
public class NotesService {
    private final Mailbox mailbox;

    public void share(String note, String address) {
        mailbox.send(address, note);
    }
}
```

```java Mailbox.java
@Component
public class Mailbox {
    public void send(String address, String text) {
        System.out.println("to " + address + ": " + text);
    }
}
```

`@RequiredArgsConstructor` is Lombok's: it writes the constructor for the `final` fields. Without Lombok, write it yourself. It needs no annotation.

A `@Controller` is a component too, and so is everything else that Summer calls: jobs, filters, sockets.

> [!NOTE]
> There is one object for the whole application, and many requests use it at the same time. Do not keep the data of one request in its fields.

## Components from other people's classes

You cannot put `@Component` on a class that is not yours. Write a method that makes the object, in a class with `@Module`:

```java Factories.java
@Module
public class Factories {

    @Provide
    static Clock clock() {
        return Clock.systemUTC();
    }
}
```

Now any constructor can take a `Clock`. The method may have parameters: they are components as well.

| Write | Effect |
|---|---|
| `@Provide` | one object, made at the start |
| `@Provide(lazy = true)` | made when it is first needed |
| `@Provide(each = true)` | a new one for everybody who asks. Summer does not close these |

## What a constructor can ask for

| Parameter | What arrives |
|---|---|
| `Mailbox mailbox` | the component of that type. An interface works too |
| `List<Mailbox> all` | all of them, sorted by `@Order` |
| `Optional<Mailbox> mailbox` | the component, if there is one |
| `Provider<Mailbox> mailbox` | a handle. Call `get()` when you need it |
| `@Config("app.title") private final String title` | a [setting](configuration.md) |
| `Events events` | to tell others that [something happened](#events) |

**Several of one type.** The name of the parameter decides. A class has its own name with a small first letter, a `@Provide` method has the
name of the method:

```java Channels.java
@Module
public class Channels {

    @Provide
    static Channel news() {
        return new Channel("news");
    }

    @Provide
    static Channel alerts() {
        return new Channel("alerts");
    }
}
```

```java Channel.java
public record Channel(String name) {
}
```

```java Editor.java
@Component
public class Editor {
    private final Channel news;

    public Editor(Channel news) {
        this.news = news;
    }

    public String writesFor() {
        return news.name();
    }
}
```

If no name fits, the build stops and lists the ones there are.

**Two that need each other.** One of them has to come first. Take `Provider<T>` on one side, and call `get()` later, not in the constructor:

```java Orders.java
@Component
public class Orders {
    private final Provider<Customers> customers;

    public Orders(Provider<Customers> customers) {
        this.customers = customers;
    }

    public String nameOf(long customer) {
        return customers.get().name(customer);
    }

    public int count(long customer) {
        return 0;
    }
}
```

```java Customers.java
@Component
@RequiredArgsConstructor
public class Customers {
    private final Orders orders;

    public String name(long id) {
        return "customer " + id;
    }

    public boolean mayBeDeleted(long id) {
        return orders.count(id) == 0;
    }
}
```

## Start and stop

```java Feed.java
@Component
public class Feed {
    private Thread reader;

    @PostInit
    void open() {
        reader = Thread.ofVirtual().start(() -> {
            // read until interrupted
        });
    }

    @PreDispose
    void close() {
        reader.interrupt();
    }
}
```

`@PostInit` is called when all components exist. What you take in your constructor has started before you. `@PreDispose` is called at the end, in the
reverse order. A component that is `AutoCloseable` needs no `@PreDispose`: it is closed.

If something else has to start before you, although you do not use it, take it in the constructor all the same.

A `@PostInit` can also be interrupted: that happens when the application is stopped while it is still starting. If yours waits for something,
let the `InterruptedException` through. The shutdown waits 5 seconds for it, then closes what there is.

## When everything has started

`Started` is an event that is published once: every `@PostInit` has run, the web server listens and the jobs run.

```java PriceList.java
@Component
public class PriceList {

    @PostInit
    void check() {
        // what has to be right before the first request
    }

    @On
    void warmUp(Started event) {
        // what no request has to wait for, such as loading the prices ahead of time
    }
}
```

| Write it in | When it runs | If it throws |
|---|---|---|
| `@PostInit` | before the port opens: no request has arrived yet | the application does not start |
| `@On` with `Started` | when the port is open: requests arrive already | the application stops |
| `@On(async = true)` with `Started` | the same, on a thread of its own | it goes to the log, and the application runs on |

## Events

An event tells everybody who is interested that something happened. The sender does not know who listens. Any object can be one:

```java NoteAdded.java
public record NoteAdded(long id, String text) {
}
```

```java Notebook.java
@Component
@RequiredArgsConstructor
public class Notebook {
    private final Events events;

    public void add(String text) {
        events.publish(new NoteAdded(1, text));
    }
}
```

```java Listeners.java
@Component
public class Listeners {

    @On
    void count(NoteAdded event) {
        System.out.println("a note was added");
    }

    @On(async = true)
    void index(NoteAdded event) {
        System.out.println("this may take its time");
    }
}
```

- `@On` runs at once, inside `publish`. If it throws, the sender gets the exception, and the listeners after it are not called.
- `@On(async = true)` runs on a thread of its own. The sender does not wait, and an exception goes to the log.
- `@Order` says who comes first. Lower numbers do.

If your application runs on several servers, an event stays on the one that published it. With [`@Shared`](../reference/core-annotations.md#shared) on the event, it reaches the others too.

## Only under a condition

| Write | The component exists |
|---|---|
| `@When(property = "app.sms")` | if the setting is there and not `false` |
| `@When(property = "app.store", is = "disk")` | if the setting has that value |
| `@When(profile = "dev")` | if the [profile](configuration.md#profiles) is on |
| `@When(missing = Clock.class)` | if there is no other one of that type |
| `@When(classPresent = "org.postgresql.Driver")` | if that class is there when you build |

```java SmsSender.java
@Component
@When(property = "app.sms")
public class SmsSender {
    public void send(String number, String text) {
        System.out.println("sms to " + number + ": " + text);
    }
}
```

Whoever uses it takes `Optional<SmsSender>`, since it may not be there.

## One per request

`@PerRequest` instead of one for all: a new object for each web request, and the same one everywhere within that request. Other components reach it
through a `Provider`:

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

```java Audit.java
@Component
@RequiredArgsConstructor
public class Audit {
    private final Provider<Trace> trace;

    public void write(String what) {
        System.out.println(trace.get().id() + " " + what);
    }
}
```
