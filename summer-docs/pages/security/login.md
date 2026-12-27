---
title: Login
group: Security
position: 400
description: Let people log in with a form, stay logged in and log out. Passwords, sessions and the login page, step by step.
---

`summer-security` knows who is calling and what they may do. As soon as it is on, **every route needs a login**, unless you open it. So nothing is open because you
forgot it.

Add `summer-security` to your `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-security</artifactId>
</dependency>
```

And to your modules:

```java Modules.java
@Use({
        ServerModule.class,
        FormLogin.class
})
public class Modules {
}
```

`FormLogin` brings all it needs. You write two things: who your users are, and a login page.

## Your users

Your own class implements `User`. Only `id()` has to be there:

```java Account.java
public record Account(String id, String email, String passwordHash) implements User {
}
```

> [!NOTE]
> Call it `passwordHash`. This name is never written into JSON, so it cannot get out by accident.

Then say how to find them:

```java Accounts.java
@Component
public class Accounts implements UserStore {
    private final Map<String, Account> accounts = new ConcurrentHashMap<>();

    public void add(String email, String password) {
        String id = UUID.randomUUID().toString();
        accounts.put(id, new Account(id, email, Passwords.hash(password)));
    }

    @Override
    public Optional<Account> byId(String id) {
        return Optional.ofNullable(accounts.get(id));
    }

    @Override
    public Optional<Account> byLogin(String login) {
        return accounts.values().stream().filter(account -> account.email().equalsIgnoreCase(login)).findFirst();
    }
}
```

In a real application, both ask the database. `login` is what somebody typed: a name or a mail address, as you like.

## The login page

It is your own, at `/login`, and it is open by itself:

```java LoginController.java
@Controller("/login")
public class LoginController {

    @Get
    LoginView page(Request request) {
        LoginView page = new LoginView();
        page.setWrong(request.rawQuery() != null && request.rawQuery().contains("error"));
        return page;
    }
}
```

```java LoginView.java
@View("login")
@Getter
@Setter
public class LoginView {
    private boolean wrong;
}
```

```html templates/login.html
<form method="post">
    <p sm-if="wrong">Wrong name or password.</p>
    <label>E-mail <input name="login"></label>
    <label>Password <input name="password" type="password"></label>
    <label><input name="remember" type="checkbox"> Stay logged in</label>
    <button>Log in</button>
</form>
```

Whoever opens a page that needs a login comes here first, and goes back there afterwards.

| Address | Does |
|---|---|
| `POST /login` | logs in, with the fields `login` and `password`, and `remember` if you like |
| `POST /logout` | logs out |

A program that does not ask for HTML gets a 204 or a 401 instead of a page.

## A login of your own

`FormLogin` decides what happens at `POST /login`. If you want something else there, such as other fields or another page afterwards, write the route yourself. `Sessions` does the login:

```java SignInController.java
@Controller("/sign-in")
@RequiredArgsConstructor
public class SignInController {
    private final Sessions sessions;

    @Get
    SignInView page(Request request) {
        SignInView page = new SignInView();
        page.setWrong("error".equals(request.rawQuery()));
        return page;
    }

    @Post
    @Public
    Redirect signIn(Form form) {
        String email = form.field("email").orElse("");
        String password = form.field("password").orElse("");
        try {
            sessions.login(email, password);
        } catch (Unauthorized e) {
            return new Redirect("/sign-in?error");
        }
        return new Redirect("/welcome");
    }
}
```

```java SignInView.java
@View("sign-in")
@Getter
@Setter
public class SignInView {
    private boolean wrong;
}
```

```html templates/sign-in.html
<form method="post">
    <p sm-if="wrong">That was not right.</p>
    <label>E-mail <input name="email"></label>
    <label>Password <input name="password" type="password"></label>
    <button>Sign in</button>
</form>
```

```properties
security.login.page=/sign-in
```

Keep `FormLogin.class` in your modules: it sends whoever is not logged in to that page, opens the page to them, and answers `POST /logout`. The limit on wrong passwords, the safe
cookie and the check for other sites are in `sessions.login`, so your route has them too.

> [!NOTE]
> With a [second factor](accounts.md), `login` throws `SecondFactorRequired` when the password was right. It is an `Unauthorized` too, so catch it first, ask for the code, and finish
> with `sessions.loginCode(code, client)`.

If there is no password at all, such as with a link in a mail, find out yourself who it is, and then:

```java
sessions.start(user);
```

This checks nothing. Call it only when you are sure.

Without `FormLogin`, take `Sessions.class` into your modules instead. Then nobody is sent to a login page, your page needs `@Public`, and you write the logout with `sessions.logout()`.

## Who is it?

```java MeController.java
@Controller("/me")
public class MeController {

    @Get
    String me() {
        Account account = Auth.user(Account.class);
        return "you are " + account.email();
    }
}
```

| Write | Get |
|---|---|
| `Auth.user(Account.class)` | your own object |
| `Auth.id()` | only the id |
| `Auth.userOrNull()` | null when nobody is logged in |
| `Auth.is("admin")`, `Auth.can("invoice:pay")` | whether they have a role or a permission |

The user is only read when something asks, and once per request at most.

In a template there is `{user}`, and `sm-if="is('admin')"`.

## Passwords

```java
String hash = Passwords.hash(password);
boolean right = Passwords.verify(password, hash);
```

That is argon2id, which is slow on purpose, so that a stolen database is of little use. Hashes made with bcrypt work too, so you can bring old accounts along. Never store a password itself.

When somebody chooses one:

```java SignUpController.java
@Controller("/sign-up")
@RequiredArgsConstructor
public class SignUpController {
    private final Accounts accounts;

    @Post
    @Public
    @Limit(value = 10, per = "1h")
    void signUp(Form form) {
        String email = form.field("email").orElseThrow(() -> new BadRequest("the email is missing"));
        String password = form.field("password").orElse("");
        Passwords.weakness(password, email).ifPresent(why -> {
            throw new BadRequest(why);
        });
        accounts.add(email, password);
    }
}
```

`weakness` says what is wrong with it: too short, one of the 10,000 most common ones, or made of the user's own name.

## Sessions

After the login, the browser has a cookie. These are the usual times, and you can [change](../reference/settings.md#login-and-sessions) them:

- after 30 minutes without a request, the user is logged out
- after 12 hours in any case
- with "stay logged in", after 30 days

A session only says who it is. Things like a shopping basket belong into your database.

Take `Sessions` for more:

| Method | Does |
|---|---|
| `login(login, password)` | logs in, if you want a route of your own instead of `/login` |
| `start(user)` | logs in without a password, for example after signing up |
| `logout()` | logs out |
| `list()`, `end(id)` | the logins of the user on all their devices, and ends one of them |
| `logoutOthers()` | ends all but this one |
| `logoutAll(userId)` | ends all of a user |
| `confirmPassword(password)` | asks again, before something important |
| `forget(userId)` | call it when you have changed a user's roles |

### Several servers, and restarts

Sessions are in memory. After a restart, everybody has to log in again, and a second server knows nothing of the first one. One line puts them into your database:

```properties
security.store=database
```

With [Redis](../data/redis.md) it can be `security.store=redis`.

## What is taken care of

- **Guessing passwords.** After 5 wrong ones in 15 minutes from one address, there is a pause.
- **Finding out who has an account.** A wrong name and a wrong password get the same answer, after the same time.
- **Forms from other sites.** They are refused. You need no tokens in your forms.
- **Stolen cookies.** Scripts cannot read them, and they only travel over HTTPS. While you develop, `localhost` works without.

> [!WARNING]
> If you test from your phone or from a container, that is not `localhost`. Set `security.require-https=false` there, and only there.
