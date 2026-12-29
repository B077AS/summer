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

1. Reads the settings, and checks all of them. If some are wrong, it lists them all and stops.
2. Creates the components.
3. Calls their `@PostInit` methods, those that others depend on first.
4. Opens the port of the web server, then starts the jobs.
5. Publishes [`Started`](components.md#when-everything-has-started).

So no request arrives before every `@PostInit` has run. If you stop the application while it is still starting, a running `@PostInit` is interrupted,
and the `@PreDispose` methods run all the same.

Then the application runs until it is stopped, with Ctrl+C or by the system. It stops in the reverse order: the server first finishes the
requests it has, and running jobs get time to end.

> [!NOTE]
> An application with neither a server nor jobs, such as a command line tool, ends when `main` ends.

## Banner and name

In a terminal, the start shows a logo and the versions. In a file or a container it is one line of the log.

```properties
summer.name=Notes
summer.banner=off
```

`summer.name` adds the name of your application. `summer.banner` is `auto`, `on` or `off`. A file `banner.txt` in your resources replaces the logo.
