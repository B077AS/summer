---
title: Who may do what
group: Security
position: 410
description: Open routes, ask for a role or a permission, protect whole areas of your site, and limit how often something is called.
---

Without a word from you, a route needs a login. Everything else is one line.

## On a route

```java InvoicesController.java
@Controller("/invoices")
public class InvoicesController {

    // whoever is logged in
    @Get
    String mine() {
        return "invoices of " + Auth.id();
    }

    // everybody
    @Get("/prices")
    @Public
    String prices() {
        return "10 a month";
    }

    // one of these roles
    @Delete("/{id}")
    @Allow({"admin", "accountant"})
    void remove(long id) {
    }

    // this permission
    @Post("/{id}/pay")
    @Can("invoice:pay")
    void pay(long id) {
    }
}
```

| Who | Gets |
|---|---|
| nobody is logged in | a browser goes to the login page, others get a 401 |
| logged in, but not allowed | a 403 |

On a controller, an annotation counts for all of its routes. One on the route wins over it.

## Roles and permissions

They come from your user:

```java Employee.java
public record Employee(String id, String passwordHash, Set<String> roles, Set<String> permissions) implements User {
}
```

Both are plain words that you choose. If all your users may do the same, leave both out.

A **role** is what somebody is, a **permission** what they may do. If you have more than two or three roles, ask for permissions in your routes: then a new role needs no change there.

## Their own things only

That Ann may read invoices does not mean that she may read Ben's. No annotation can know that, so ask in your code:

```java Invoice.java
public record Invoice(long id, String ownerId, String text) {
}
```

```java Invoices.java
@Component
public class Invoices {
    private final Map<Long, Invoice> all = new ConcurrentHashMap<>();

    public Invoice mine(long id) {
        Invoice invoice = all.get(id);
        if (invoice == null || !invoice.ownerId().equals(Auth.id())) {
            throw new NotFound("there is no invoice " + id);
        }
        return invoice;
    }
}
```

A 404 for both cases, so that nobody learns which numbers exist.

> [!WARNING]
> This is the mistake that is made most often. Ask yourself for each `{id}` in an address: may this user see this one?

## Whole areas

Rules for addresses are in a component. They count for static files, too:

```java AppRules.java
@Component
public class AppRules implements SecurityRules {

    @Override
    public void rules(Rules rules) {
        rules.open("/", "/css/**", "/images/**");
        rules.group("/admin/**").role("admin");
        rules.group("/reports/**").can("report:read");
        rules.group("/api/**").by(ApiKeys.class);
    }
}
```

| Write | Means |
|---|---|
| `open(...)` | no login is needed here |
| `group("/admin/**")` | a login is needed here |
| `.role("a", "b")` | and one of these roles |
| `.can("x")` | and this permission |
| `.by(ApiKeys.class)` | and they have to have logged in this way |
| `site("blog")` | the rules after it count for this [site](../web/several-sites.md) |

`*` is one part of the address, and `/**` at the end is everything below. The first rule that fits counts. A route in such an area can ask for more, but not for less: `@Public` below
`/admin` does not get past the role.

To turn it round, so that everything is open unless you say otherwise, set `security.default=public`.

## Not too often

```java ContactController.java
@Controller("/contact")
public class ContactController {

    @Post
    @Public
    @Limit(value = 5, per = "1h")
    void send(Form form) {
    }
}
```

Five messages at once are fine, then one more every twelve minutes. Whoever sends more gets a 429, with the time to wait.

Behind a login it is counted for each user, otherwise for each address. If you have a proxy in front, [say so](../live/going-live.md#behind-a-proxy), or all visitors look like one.

For a limit of your own, such as three messages for each customer, take the `RateLimiter`:

```java Messages.java
@Component
@RequiredArgsConstructor
public class Messages {
    private final RateLimiter limits;

    public void send(String customer, String text) {
        limits.check("message:" + customer, 3, Duration.ofDays(1));
    }
}
```

## Check it in a test

```java RulesTest.java
@SummerTest(Main.class)
class RulesTest {

    @Test
    void onlyThePricesAreOpen(SecurityGuard guard) {
        assertEquals(List.of("GET /invoices/prices", "POST /contact"), guard.publicRoutes());
    }

    @Test
    void strangersPayNothing(TestClient client) {
        client.post("/invoices/7/pay").send().expect(401);
        client.asUser("ben").post("/invoices/7/pay").send().expect(403);
    }
}
```

```java Main.java
@App
@Use({ServerModule.class, Security.class, ApiKeys.class})
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```java Partners.java
@Component
public class Partners implements ApiKeyStore {

    @Override
    public Optional<User> byKeyHash(String hash) {
        return Optional.empty();
    }
}
```

The first test fails as soon as somebody opens a route without telling you.
