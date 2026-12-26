---
title: Several languages
group: Pages
position: 220
description: Write the texts of your pages in files, one for each language, and let the visitor's browser choose.
---

Put the texts into a file, and use their names in the page:

```properties messages.properties
shop.title=Our shop
shop.items=There are {0} things in it
shop.empty=It is empty
```

```properties messages_it.properties
shop.title=Il nostro negozio
shop.items=Ci sono {0} cose
shop.empty=È vuoto
```

```java ShopPage.java
@View("shop")
@Getter
@Setter
public class ShopPage {
    private int items;
}
```

```html templates/shop.html
<html lang="{lang()}">
<body>
    <h1>{msg('shop.title')}</h1>
    <p sm-if="items > 0">{msg('shop.items', items)}</p>
    <p sm-else>{msg('shop.empty')}</p>
</body>
</html>
```

The files are in `src/main/resources`, in UTF-8. `messages.properties` is English, `messages_it.properties` Italian, `messages_de_CH.properties` the German of
Switzerland.

`{0}` is the first value after the name, `{1}` the second, and so on up to `{9}`.

The build checks the names. One that is not in `messages.properties` does not compile, and neither does a translation of a text that is not there.

## Which language

1. the cookie `lang`, if there is one
2. what the browser asks for
3. English

So a menu for the language only has to set a cookie:

```java LanguageController.java
@Controller("/language")
public class LanguageController {

    @Post
    Redirect choose(Form form, Response response) {
        SetCookie.of("lang", form.field("to").orElse("en")).maxAge(Duration.ofDays(365)).addTo(response);
        return new Redirect("/");
    }
}
```

Dates and numbers follow the same language.

## Mistakes in forms, and "5 minutes ago"

These come from Summer, in English. To translate them, give them a text:

| Name | Text in English |
|---|---|
| `error.required` | required |
| `error.min-characters`, `error.max-characters` | at least {0} characters, at most {0} characters |
| `error.min-elements`, `error.max-elements` | at least {0} elements, at most {0} elements |
| `error.min`, `error.max` | at least {0}, at most {0} |
| `error.number` | not a number |
| `error.format` | has the wrong format |
| `error.email` | not an e-mail address |
| `error.invalid` | invalid value |

`{0}` is the number from your rule.

For the filter `ago` there are `ago.now`, `ago.past`, `ago.future`, and each of the units, such as `ago.minute` and `ago.minutes`.
