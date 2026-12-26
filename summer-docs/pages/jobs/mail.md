---
title: Mail
group: Jobs and mail
position: 510
description: Send mail as text or as a page, with files, without losing any, and try it without bothering anybody.
---

Add `summer-mail` to your `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-mail</artifactId>
</dependency>
```

And `Mailer.class` to your modules. Then tell it the mail server of your provider:

```properties
mail.host=smtp.example.com
mail.user=shop@example.com
mail.password=${MAIL_PASSWORD}
mail.from=Beach shop <shop@example.com>
```

```java Welcome.java
@Component
@RequiredArgsConstructor
public class Welcome {
    private final Mailer mailer;

    public void send(String email, String name) {
        mailer.send(Mail.to(email)
                .subject("Welcome")
                .text("Hello " + name + ", it is nice to have you here."));
    }
}
```

## The message

| Method | Sets |
|---|---|
| `to`, `cc`, `bcc` | who gets it, one or several |
| `from` | who it is from, instead of `mail.from` |
| `replyTo` | where answers go |
| `subject` | the subject |
| `text` | the text |
| `html` | the text as HTML |
| `page` | a [page](../pages/templates.md) of yours as the text |
| `lang` | the language of that page |
| `attach` | a file |
| `inline` | a picture that the HTML shows with `cid:name` |
| `unsubscribe` | the address for "unsubscribe" |
| `inReplyTo` | the id of the message that this one answers |
| `header` | any other header |

With `html` or `page`, a plain text for old programs is made by itself.

```java Receipt.java
@View("receipt")
@Getter
@Setter
public class Receipt {
    private String name;
    private int number;
}
```

```html templates/receipt.html
<h1>Thank you, {name}!</h1>
<p>Your order {number} is on its way.</p>
```

```java Receipts.java
@Component
@RequiredArgsConstructor
public class Receipts {
    private final Mailer mailer;

    public void send(String email, String name, int number, byte[] pdf) {
        Receipt page = new Receipt();
        page.setName(name);
        page.setNumber(number);
        mailer.send(Mail.to(email)
                .subject("Order " + number)
                .page(page)
                .attach("receipt.pdf", pdf));
    }
}
```

Links in a mail have to be complete: `{url('/orders')}` with `web.url` does that. Mail programs know little CSS, so write it into the `style` of each element.

## Three ways to send

| Write | Waits | If the server is away |
|---|---|---|
| `mailer.send(mail)` | until the server has taken it | throws a `MailException` |
| `mailer.later(mail)` | not at all | tries three more times, for about a minute. A restart loses it |
| `outbox.send(mail)` | until it is stored | tries for about half an hour, also after a restart |

## Never lose a message

For everything that has to arrive, take the `Outbox`. It needs a database:

```java
@Use({
        Mailer.class,
        Outbox.class,
        Scheduler.class,
        Database.class
})
```

```properties
scheduler.store=database
```

```java Orders.java
@Component
@RequiredArgsConstructor
public class Orders {
    private final Outbox outbox;

    @Tx
    public void place(String email) {
        // ... save the order
        outbox.send(Mail.to(email).subject("Thank you").text("We have your order."));
    }
}
```

In a `@Tx` it is part of the transaction: if the order is not saved, no mail goes out.

## While you develop

Nobody should get your tests. Write the mail to a folder, and open the files with your mail program:

```properties application-dev.properties
mail.folder=target/mail
```

In a test, keep them:

```java WelcomeTest.java
@SummerTest(value = Main.class, properties = {"mail.capture=true", "mail.from=shop@example.com"})
class WelcomeTest {

    @Test
    void itSaysHello(Welcome welcome, Mailer mailer) {
        welcome.send("ann@example.com", "Ann");

        Sent mail = mailer.sent().getFirst();
        assertEquals("Welcome", mail.subject());
        assertTrue(mail.text().contains("Hello Ann"));
    }
}
```

```java Main.java
@App
@Use({ServerModule.class, Mailer.class, Pages.class, Outbox.class, Scheduler.class, Database.class})
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

## Does it arrive, or is it spam?

That depends on your domain and not on your code. Three entries in the DNS say that the mail is really from you. They are called SPF, DKIM and DMARC, and your provider tells you what to enter. Most providers sign the messages
for you. If yours does not, Summer can:

```properties
mail.dkim.domain=example.com
mail.dkim.selector=summer
mail.dkim.key=dkim.pem
```

The connection to the mail server is always encrypted, and its certificate is checked.

Summer was tried with a mail server for tests, and not yet with every large provider.
