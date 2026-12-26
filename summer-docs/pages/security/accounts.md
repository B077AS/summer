---
title: Second factor and new passwords
group: Security
position: 420
description: Codes from an authenticator app, recovery codes, "I forgot my password", and a log of what happens to accounts.
---

This goes on from [Login](login.md).

## Forgotten passwords

Add `PasswordReset.class` to your modules. It brings two routes:

| Route | Fields | Does |
|---|---|---|
| `POST /password/forgot` | `login` | sends a link to the user |
| `POST /password/reset` | `token`, `password` | sets the new password |

You write how the link gets to the user, and how the new password is saved:

```java Account.java
public record Account(String id, String email, String passwordHash) implements User {
}
```

```java Accounts.java
@Component
public class Accounts implements UserStore {
    private final Map<String, Account> accounts = new ConcurrentHashMap<>();

    @Override
    public Optional<Account> byId(String id) {
        return Optional.ofNullable(accounts.get(id));
    }

    @Override
    public Optional<Account> byLogin(String login) {
        return accounts.values().stream().filter(account -> account.email().equals(login)).findFirst();
    }

    @Override
    public void passwordChanged(User user, String hash) {
        Account old = accounts.get(user.id());
        accounts.put(user.id(), new Account(old.id(), old.email(), hash));
    }
}
```

```java ResetMail.java
@Component
@RequiredArgsConstructor
public class ResetMail implements ResetMessages {
    private final Mailer mailer;
    @Config("web.url")
    private final String url;

    @Override
    public void send(User user, String token) {
        Account account = (Account) user;
        mailer.send(Mail.to(account.email())
                .subject("Your new password")
                .text("Choose one here, within 15 minutes: " + url + "/new-password?token=" + token));
    }
}
```

`/new-password` is a page of yours with a form that sends `token` and `password` to `/password/reset`.

A link works once. Afterwards the user is logged out everywhere, on all devices. Whoever asks for an address without an account gets the same answer, so nobody can find out who has one.

## A second factor

With `Totp.class`, users can protect their account with the six digits from an app such as Google Authenticator or Aegis.

It needs a key that encrypts what is stored, and a place that survives a restart:

```properties
security.store=database
security.totp.key=${TOTP_KEY}
security.totp.issuer=Beach shop
```

Make the key once, with `openssl rand -base64 32`, and keep it safe. **Without it, no code works any more.**

You write the routes to switch it on and off:

```java FactorController.java
@Controller("/2fa")
@RequiredArgsConstructor
public class FactorController {
    private final Totp totp;

    // the address to show as a QR code
    @Post("/setup")
    Totp.Setup setup(Form form) {
        return totp.begin(form.field("password").orElse(""));
    }

    // the first code from the app. The answer is ten recovery codes, shown only now
    @Post("/confirm")
    List<String> confirm(Form form) {
        return totp.confirm(form.field("code").orElse(""));
    }

    @Post("/off")
    void off(Form form) {
        totp.disable(form.field("password").orElse(""), form.field("code").orElse(""));
    }
}
```

After the password, such a user comes back to your login page with `?code` in the address. Show a form there that sends the field `code` to `/login/code`.

A recovery code works in place of a code from the app, once each, for those who have lost their phone.

To make it a duty for everybody:

```properties
security.totp.required=true
```

## Who did what

Logins, wrong logins and refusals are in the log, one line each:

```text
LoginFailed login="ann" method=password address=192.0.2.1
```

To do something yourself, listen to the events:

```java Alarm.java
@Component
public class Alarm {

    @On(async = true)
    void lockedOut(SecurityEvent.LockedOut event) {
        System.out.println(event.login() + " has to wait for " + event.seconds() + " seconds");
    }
}
```

| Event | When |
|---|---|
| `LoggedIn`, `LoggedOut` | somebody logs in or out |
| `LoginFailed` | a wrong password, key or token |
| `LockedOut` | too many wrong ones |
| `Denied` | a user is not allowed to do something |
| `FactorEnrolled`, `FactorRemoved` | the second factor is switched on or off |
| `RecoveryCodeUsed` | somebody logs in with a recovery code |
| `PasswordReset` | a new password by link |
| `TokenReused` | an old refresh token is used again, so probably somebody has stolen it |

They are all inside `SecurityEvent`.
