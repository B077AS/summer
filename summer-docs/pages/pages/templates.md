---
title: HTML pages
group: Pages
position: 200
description: Write pages as HTML files with your data in them, checked by the build, with layouts and components of your own.
---

`summer-pages` makes HTML on the server. A page is two things: a class with the data, and an HTML file that shows it. Add `summer-pages` to your `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-pages</artifactId>
</dependency>
```

And `Pages.class` to your modules.

## A first page

```java Order.java
public record Order(int number, String customer, BigDecimal total, LocalDate due, boolean paid) {
}
```

```java OrdersPage.java
@View("orders")
@Getter
@Setter
public class OrdersPage {
    private String title;
    private List<Order> orders;
}
```

```html templates/orders.html
<!doctype html>
<html lang="en">
<head>
    <title>{title}</title>
</head>
<body>
    <h1>{title}</h1>
    <ul>
        <li sm-each="order : orders">
            {order.customer} pays {order.total | number:'0.00'} until {order.due | date}
            <b sm-if="order.paid">paid</b>
            <b sm-else>open</b>
        </li>
        <li sm-empty>There are no orders.</li>
    </ul>
</body>
</html>
```

```java OrdersController.java
@Controller("/orders")
public class OrdersController {

    @Get
    OrdersPage orders() {
        OrdersPage page = new OrdersPage();
        page.setTitle("Orders");
        page.setOrders(List.of(new Order(1, "Ann", new BigDecimal("12.5"), LocalDate.now(), false)));
        return page;
    }
}
```

The file is `src/main/resources/templates/orders.html`.

Templates are checked by the build. If you write `{order.custmer}`, it does not compile, and the message names the file and the line. Elements have to be closed, `<p>`
and `<li>` too.

## Show a value

`{...}` shows what is in it, in a text or in an attribute: `<a href="/orders/{order.number}">`.

| Write | Get |
|---|---|
| `{order.customer}` | an attribute. If `order` is missing, nothing is shown, and nothing breaks |
| `{order.note or 'no note'}` | something else when it is missing |
| `{order.total * 2}` | `+ - * / %` |
| `{order.customer.length()}` | the result of a method |
| `{raw(text)}` | HTML that is already finished. **Only for text you trust** |
| `\{` | a brace |

Everything else you show is made safe. If a customer is called `<script>`, the page shows that text and runs nothing.

### Filters

A filter comes after a `|`:

| Filter | Shows |
|---|---|
| `date`, `time`, `datetime` | in the way of the reader's language. Or in yours: `{due \| date:'dd.MM.yyyy'}` |
| `number` | a number, also with a pattern: `number:'0.00'` |
| `ago` | "5 minutes ago" |
| `upper`, `lower` | in capitals, or in small letters |

## Conditions

```html
<p sm-if="total > 100">Free delivery</p>
<p sm-else sm-if="total > 50">Delivery is 5</p>
<p sm-else>Delivery is 10</p>
```

Words, not signs: `and`, `or`, `not`. Compare with `==`, `!=`, `<`, `<=`, `>`, `>=`. There is no `null`: `sm-if="order.note"` means that there is one.

For the values of an enum:

```java State.java
public enum State {
    NEW,
    SENT,
    LOST
}
```

```java ParcelPage.java
@View("parcel")
@Getter
@Setter
public class ParcelPage {
    private State state;
    private boolean late;
}
```

```html templates/parcel.html
<div sm-match="state">
    <p sm-case="NEW">We are packing it.</p>
    <p sm-case="SENT">It is on its way.</p>
    <p sm-case="LOST">We are looking for it.</p>
</div>
<p class="parcel" sm-class.late="late">...</p>
```

If you forget one of the values, the build tells you. `sm-else` is for all others.

## Lists

`sm-each="order : orders"` repeats the element. `sm-each="order, i : orders"` counts too, from 0. An `sm-if` on the same element leaves some out. The
element after it with `sm-empty` is shown when there was nothing.

To repeat or decide without an element of its own, use `<block>`, which is not in the page.

## All attributes

| Attribute | Effect |
|---|---|
| `sm-if`, `sm-else` | the element is there, or not |
| `sm-each`, `sm-empty` | repeat it, and what to show for an empty list |
| `sm-match`, `sm-case` | one of several |
| `sm-show` | the element is there but hidden when the condition is false. Not for secrets |
| `sm-class.name` | adds the class `name` when the condition is true |
| `sm-fragment` | a part that can be sent [alone](htmx.md#how-summer-finds-the-part), for htmx |
| `sm-modal`, `sm-close` | open a link [in a window](page-forms.md#a-window-over-the-page) over the page, and close it |
| `sm-slot` | which place of a component this goes to |

An attribute like `disabled="{closed}"` is there when `closed` is true.

## Components and layouts

`<sm-name>` is the file `templates/components/name.html`. `<params/>` in it says what it takes, and `<slot/>` where the content goes. A layout is just a big
component:

```html templates/components/layout.html
<params title theme="light"/>
<!doctype html>
<html lang="en">
<head>
    <title>{title}</title>
    <link rel="stylesheet" href="/site.css">
    <script src="/summer/htmx.js" defer></script>
    <script src="/summer/pages.js" defer></script>
</head>
<body class="{theme}">
    <nav><slot name="menu"/></nav>
    <h1>{title}</h1>
    <slot/>
</body>
</html>
```

```html templates/about.html
<sm-layout title="About us">
    <a sm-slot="menu" href="/">Home</a>
    <p>We are {people} people.</p>
</sm-layout>
```

```java AboutPage.java
@View("about")
@Getter
@Setter
public class AboutPage {
    private int people;
}
```

`title` has to be given, since it has no default. `theme` is `light` if nobody says otherwise. What is inside `<slot>...</slot>` is shown if the page gives nothing.

A component sees only what it is given.

## The same on every page

The version in the footer, or the name of the shop: make a class with `@EveryPage`, and every template has it.

```java SiteInfo.java
@EveryPage("site")
public class SiteInfo {

    public String version() {
        return "1.4.0";
    }
}
```

`{site.version}` then works everywhere, without passing it on.

## Values for JavaScript

Write `// @page` and the name above a line. The value you write there is only an example, so the file works in a browser on its own:

```java ChartPage.java
@View("chart")
@Getter
@Setter
public class ChartPage {
    private String currency;
    private List<Order> orders;
}
```

```html templates/chart.html
<script>
    // @page
    const currency = "EUR";
    // @page
    const orders = [{ number: 1, total: 12.5 }];
</script>
```

Only `number` and `total` of each order are sent, because the example has only these.

## Pages of a long list

`Page.of(list, number, 20)` is one part of a list, and `<sm-pager>` the links to the others. From a database, a [query](../data/tables-and-queries.md#one-page-of-many)
gives you such a `Page` directly.

```html
<sm-pager of="{orders}"/>
```

## While you write

```sh
mvn summer:dev
```

Save a file, and the page in the browser reloads itself after some seconds. It needs `<script src="/summer/pages.js" defer></script>` in the page.

In `mvn package` the templates become Java classes, so nothing is read or parsed while your application runs.
