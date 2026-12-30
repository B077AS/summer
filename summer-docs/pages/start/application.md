---
title: How an application is built
group: Start
position: 20
description: The application class, the list of modules, and what the build and the start do with them.
---

A Summer application is an ordinary Java program. It has a `main` method, and a build that writes the code that connects your classes.

## The application class

```java NotesApp.java
@App
@Use(Modules.class)
public class NotesApp {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

- `@App` marks the application. There is one.
- `@Use` names what you take from libraries.
- `Summer.run` creates your components, starts them, and keeps the program running.

> [!TIP]
> Always pass `args` on. Without them, `java -jar app.jar --server.port=9000` ignores the port, and nobody tells you.

## The modules

Being on the class path is not enough: a library only does something when you name it. The place for that is a class of its own, with one
line for each:

```java Modules.java
@Use({
        ServerModule.class,
        Pages.class,
        Scheduler.class
})
public class Modules {
}
```

So one short file tells everything the application is made of. These are Summer's own:

| Write | Add to `pom.xml` | What you get |
|---|---|---|
| `ServerModule.class` | `summer-starter` | The web server |
| `Database.class` | `summer-data` | Repositories, transactions, connection pool |
| `Redis.class` | `summer-redis` | What several servers share: values, counters, locks, sessions, caches |
| `Security.class` | `summer-security` | Login, sessions, tokens, access rules |
| `Pages.class` | `summer-pages` | HTML pages |
| `Scheduler.class` | `summer-scheduler` | Jobs |
| `Mailer.class` | `summer-mail` | Mail |

If you use something without naming its module, such as a repository without `Database.class`, the build stops and says which line is missing. The same goes for
`summer-security`: with the jar there and no `Security.class`, every route would be open, so that does not compile.

## Your classes

You do not list your own classes. The build finds the ones with an annotation such as `@Component` or `@Controller`, wherever they are in your
project. How they get to each other is on the page about [components](components.md).

A layout that works well for web applications has one package per kind of class:

```text
src/main/java/com/example/notes/
    NotesApp.java
    config/        Modules.java, settings
    controller/    the routes
    service/       the logic
    repository/    the database
    model/         the data
    view/          what the pages show
src/main/resources/
    application.properties
    static/        files served as they are: styles, images
    templates/     HTML pages
```

Summer does not ask for it. Any other works too.

## What the build does

While Maven compiles your code, Summer reads the annotations and writes a class next to your application: `NotesAppWiring`. It is plain Java,
it creates every component in the right order, and it knows every route. You find it in
`target/generated-sources/annotations`, and can read it or stop in it with a debugger.

Nothing is searched or guessed when the program starts. That is why mistakes show up in the build:

```text
NotesService.java:[12,30] NotesService(Clock clock): no component of type Clock.
Is it missing @Component, or in a library that needs @Use?
```

Among what does not compile:

- a component that nobody provides, or two that need each other
- two routes with the same address
- a route parameter that cannot be read from a request
- a page that shows something that does not exist

## What the start does

When you run the application, this happens, always in this order:

```text
settings → constructors → @Setup → web server → jobs → Started
```

1. **The settings are read** and checked. If some are wrong, all of them are listed, and it stops.
2. **The components are created.** Their constructors run, and what a constructor takes is created before it. Nothing is running yet: you cannot publish events here.
   A component from `@Provide(lazy = true)` waits until somebody uses it.
3. **`@Setup` methods run**, in the same order: what you take in your constructor is ready before you are. The database brings its tables up to date
   (see [`db.schema`](../data/changing-tables.md)) and tries every query in this step too, before the `@Setup` of whatever takes a repository.
4. **The web server opens its port.** From here on requests arrive, and `server.port()` has a value.
5. **[Jobs](../jobs/jobs.md) start.**
6. The log says how many components started, and how long it took.
7. **[`Started`](components.md#when-everything-has-started) is published.**

```java Startup.java
@Component
public class Startup {

    public Startup() {
        System.out.println("1. created");
    }

    @Setup
    void setup() {
        System.out.println("2. getting ready: no request can arrive yet");
    }

    @On
    void started(Started event) {
        System.out.println("3. the application is up");
    }

    @Teardown
    void teardown() {
        System.out.println("4. stopping");
    }
}
```

### Where to put what

| You want to | Put it in |
|---|---|
| keep what you were given, set up fields | the constructor |
| open a file or a connection, load data, check that something is right, before anybody can reach you | `@Setup` |
| do something once the application is up, such as calling your own server | `@On` with `Started` |
| do something slow that no request has to wait for | `@On(async = true)` with `Started` |
| clean up at the end | `@Teardown`, or make the component `AutoCloseable` |

### When the start fails

If a constructor or a `@Setup` throws, the application does not start, and what was already created is torn down again. The same happens if you stop the
application while it is still starting: a running `@Setup` is interrupted, and the shutdown waits 5 seconds for it.

So a `@Teardown` may run although its `@Setup` never did. Write it so that this is no problem.

## What the stop does

The application runs until it is stopped, with Ctrl+C or by the system. Then:

1. **Jobs stop.** No new one starts, and the running ones get 30 seconds (`scheduler.shutdown-wait`). The web server still takes requests meanwhile.
2. **The components are torn down**, the one that was created last first. So the web server takes no new requests and gives the running ones 10 seconds
   (`server.shutdown-grace`) before the services and the database that they use are closed.

`@Teardown` is called in the second step, and `close()` on a component that is `AutoCloseable`. Neither runs if the process is killed outright
(`kill -9`) or the machine loses power, so do not rely on them as the only way to save something.

> [!NOTE]
> An application with neither a server nor jobs, such as a command line tool, ends when `main` ends.

## Banner and name

In a terminal, the start shows a logo and the versions. In a file or a container it is one line of the log.

```properties
summer.name=Notes
summer.banner=off
```

`summer.name` adds the name of your application. `summer.banner` is `auto`, `on` or `off`. A file `banner.txt` in your resources replaces the logo.
