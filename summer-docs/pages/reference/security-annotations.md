---
title: Security annotations
group: Reference
position: 950
description: Who may call a route, and how often: every annotation with its values and an example.
---

These are in `summer-security`. The guides: [Login](../security/login.md), [Who may do what](../security/permissions.md). Switch it on with `@Use(Security.class)`. From then on every route needs a login, unless you open it.

They work on routes, on WebSockets and on their messages. On a method they count instead of what the class says.

## `@Public`

Everybody may call it, without a login.

**Goes on:** a route, a controller or a socket. **Values:** none.

> [!NOTE]
> If your `SecurityRules` ask for a role on this address, that still counts.

## `@Allow`

Only for those who are logged in. With roles: only for those who have one of them.

**Goes on:** a route, a controller, a socket, or a method that receives messages.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | texts | none | the roles. Without any, a login is enough |

## `@Can`

Only for those who are logged in and have a certain permission.

**Goes on:** a route, a controller, a socket, or a method that receives messages.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the permission |

## `@Limit`

How often it may be called. After that the answer is a 429, which says when to try again. Behind a login it is counted for each user, otherwise for each address.

**Goes on:** a route, a socket for opening it, or a method that receives messages. On a controller it counts for each of its routes separately.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | number | required | how many times at once |
| `per` | duration | required | the time in which that many come back, evenly: `10s`, `1m`, `1h` |

```java InvoicesController.java
@Controller("/invoices")
@Allow
@Limit(value = 100, per = "1m")
public class InvoicesController {

    // logged in, because the class says so
    @Get
    String mine() {
        return "the invoices of " + Auth.id();
    }

    @Get("/prices")
    @Public
    String prices() {
        return "for everybody";
    }

    @Delete("/{id}")
    @Allow({"admin", "accountant"})
    void remove(long id) {
    }

    @Post("/{id}/pay")
    @Can("invoice:pay")
    @Limit(value = 5, per = "1h")
    void pay(long id) {
    }
}
```

> [!TIP]
> Behind a proxy, set `web.forwarded.trusted`. Otherwise all strangers have the address of the proxy, and share one limit.
