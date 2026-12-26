---
title: Several websites
group: Web
position: 130
description: Serve a shop and a blog from one application, each with its own domain, routes, static files and pages.
---

One application can be several websites. They share your components, users and database, and each has its own addresses.

## Name them

The site you already have needs no name. Give one to every further site. For a third one, add another `@Site`:

```java Main.java
@App
@Use(ServerModule.class)
@Site("blog")
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

A controller says where it belongs:

```java HomeController.java
@Controller
public class HomeController {

    @Get("/")
    String home() {
        return "the shop";
    }
}
```

```java BlogController.java
@Controller(site = "blog")
public class BlogController {

    @Get("/")
    String home() {
        return "the blog";
    }
}
```

## Say where they are

By domain, on the same port:

```properties
server.sites.blog.domain=blog.example.com,blog.localhost
```

Or on a port of its own, here for a site `admin` that only this computer can reach:

```properties
server.sites.admin.port=8081
server.sites.admin.host=127.0.0.1
```

Names that end with `.localhost` always lead to your own computer, so `http://blog.localhost:8080` works while you develop.

A domain that no site has gets the main site. Behind a proxy such as nginx, make sure that it passes the `Host` header on.

## What is shared, and what is not

| Shared by all | Its own for each site |
|---|---|
| components, database, jobs | controllers and sockets |
| users and roles | the login: whoever logs in on one is not logged in on the other |
| templates | static files: `static/blog/` belongs to the site `blog` |
| the `web.*` settings | those under `web.sites.<name>.*`, which win |

`@Catch` methods in a component count for all sites. Those in a controller count for the site of that controller.

A controller from a library belongs to the main site. For another one, list it there, such as the login form:

```java
@Site(value = "admin", use = FormLogin.class)
```

## In a test

```java BlogTest.java
@SummerTest(Main.class)
class BlogTest {

    @Test
    void theBlogAnswers(Container app) {
        TestClient blog = TestClient.to(app, "blog");

        assertEquals("the blog", blog.get("/").send().expect(200).text());
    }
}
```
