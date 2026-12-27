---
title: Page annotations
group: Reference
position: 960
description: The two annotations of summer-pages, for a page and for what every page may show.
---

These are in `summer-pages`. Switch it on with `@Use(Pages.class)`. The guides: [HTML pages](../pages/templates.md), [Forms in pages](../pages/page-forms.md), [htmx](../pages/htmx.md).

## `@View`

A page. A route that returns it answers with HTML. The template shows its attributes by name, such as `{title}`.

**Goes on:** a class with getters, or a record.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the template: `orders` is `templates/orders.html` |
| `components` | text | none | a folder in `templates/` where components are looked for first, before `templates/components/` |

```java Order.java
public record Order(String name) {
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
<h1>{title}</h1>
<ul>
    <li sm-each="o : orders">{o.name}</li>
</ul>
```

An attribute is there each time the page is loaded. For something that is shown once, such as "Saved", see `Redirect.once`.

## `@EveryPage`

Something that all pages can show without being given it, such as the version of the application.

**Goes on:** a component, or a class with `@Config`.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the name in templates |

```java SiteInfo.java
@EveryPage("site")
public class SiteInfo {

    public String version() {
        return "1.4.0";
    }
}
```

```html
<footer>Version {site.version}</footer>
```

The method is called each time a page shows it, so it should be quick.
