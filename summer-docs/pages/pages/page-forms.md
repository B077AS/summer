---
title: Forms in pages
group: Pages
position: 210
description: Check what a visitor typed, show mistakes next to the fields, say "Saved" once, and change parts of a page.
---

## A form with checks

A record says what the form has, and which rules there are:

```java NewGuest.java
import io.github.b077as.summer.web.Length;

public record NewGuest(@Length(min = 2, max = 60) String name, @Email String email, @Range(min = 1, max = 12) int nights) {
}
```

The page gets an `Input` of it, which is what was typed together with what is wrong:

```java GuestPage.java
@View("guest")
@Getter
@Setter
public class GuestPage {
    private Input<NewGuest> form;
}
```

```html templates/guest.html
<p class="saved" sm-if="once('saved')">{once('saved')}</p>
<form method="post" action="/guests">
    <label>Name <input name="name" value="{form.text('name')}"></label>
    <p class="error" sm-if="error(form, 'name')">{error(form, 'name')}</p>

    <label>E-mail <input name="email" value="{form.text('email')}"></label>
    <p class="error" sm-if="error(form, 'email')">{error(form, 'email')}</p>

    <label>Nights <input name="nights" value="{form.text('nights')}"></label>
    <p class="error" sm-if="error(form, 'nights')">{error(form, 'nights')}</p>

    <button>Book</button>
</form>
```

```java GuestsController.java
@Controller("/guests")
public class GuestsController {

    @Get
    GuestPage empty() {
        return show(Input.empty());
    }

    @Post
    GuestPage book(Input<NewGuest> form) {
        if (form.ok() && form.value().name().equals("Ann")) {
            form.reject("name", "Ann is here already");
        }
        if (!form.ok()) {
            return show(form);
        }
        throw new Redirect("/guests").once("saved", form.value().name() + " is booked");
    }

    private GuestPage show(Input<NewGuest> form) {
        GuestPage page = new GuestPage();
        page.setForm(form);
        return page;
    }
}
```

If something is wrong, the visitor sees the same page again, with everything they typed and the mistakes next to the fields.

| `Input` | Gives |
|---|---|
| `ok()` | whether everything is right |
| `value()` | your record. Ask `ok()` first |
| `text(field)` | what was typed, for the `value` of the field |
| `errors()` | all mistakes, by field |
| `reject(field, text)` | adds a mistake that only you can know |

A checkbox is a `boolean`: not ticked is `false`. A field that may be empty is an `Optional`. Several with one name are a `List`.

## Shown once, or always

**Always:** an attribute of the page. Your route sets it each time the page is loaded, so it is still there after a reload.

**Once:** `new Redirect("/guests").once("saved", "...")`. The next page shows it with `{once('saved')}`, and after a reload it is gone. That is right for
"Saved". It travels in a cookie for a minute at most, so keep it short, and put no secrets in it.

Why the redirect? Without it, a reload would send the form again.

## Redirects

| Write | Status | For |
|---|---|---|
| `new Redirect("/orders")` | 303 | "go on there", after a form |
| `Redirect.permanent("/new")` | 308 | a page that has moved for good |

A route that always redirects can return it. One that otherwise shows a page throws it, as above. It only leads to addresses of your own site.

## Change a part of the page

With [htmx](https://htmx.org), a click changes a part of the page and leaves the rest. It is included:

```html
<script src="/summer/htmx.js" defer></script>
<script src="/summer/pages.js" defer></script>
```

Mark the part with `sm-fragment` and an `id`:

```java CounterPage.java
@View("counter")
@Getter
@Setter
public class CounterPage {
    private int count;
}
```

```html templates/counter.html
<h1>Votes</h1>
<section id="votes" sm-fragment>
    <p>{count} votes</p>
    <button hx-post="/votes" hx-target="#votes">Vote</button>
</section>
```

```java VotesController.java
@Controller("/votes")
public class VotesController {
    private final AtomicInteger votes = new AtomicInteger();

    @Get
    CounterPage show() {
        CounterPage page = new CounterPage();
        page.setCount(votes.get());
        return page;
    }

    @Post
    CounterPage vote() {
        votes.incrementAndGet();
        return show();
    }
}
```

Your route returns the whole page, as always. Summer sees that only `votes` was asked for, and sends that part.

## A window over the page

```html
<a sm-modal href="/guests/7">Details</a>
```

This opens the page in a window over the current one. If that page has a fragment named `modal`, only this part is shown. A form inside is sent from the window. If the
answer is HTML, it stays open and shows it; if the route returns nothing, it closes and the page behind is loaded again. `sm-close` on a button closes it.

Without JavaScript it is an ordinary link.

## Is it safe?

- Forms from other websites are refused. You need no hidden field with a token.
- What visitors typed is shown as text, never as HTML.
- A route with `@Get` should change nothing: a link from anywhere can call it.
