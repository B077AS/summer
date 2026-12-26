---
title: Search engines
group: Pages
position: 230
description: Titles, previews for shared links, a sitemap, structured data and moved pages, so that people find your site.
---

## The public address

Search engines and shared links need whole addresses. Say once what yours is:

```properties
web.url=https://example.com
```

Then `{url('/shop')}` is `https://example.com/shop` in any template. Another [site](../web/several-sites.md) has its own: `web.sites.blog.url`.

## Title, description and preview

One element in the `<head>` writes all of it:

```java ArticlePage.java
@View("article")
@Getter
@Setter
public class ArticlePage {
    private String title;
    private String summary;
    private String path;
}
```

```html templates/article.html
<!doctype html>
<html lang="en">
<head>
    <sm-seo title="{title}" description="{summary}" image="/preview.png" site="Beach news"/>
    <script type="application/ld+json">
        {
            "@context": "https://schema.org",
            "@type": "Article",
            "headline": "{title}",
            "url": "{url(path)}"
        }
    </script>
</head>
<body>
    <h1>{title}</h1>
</body>
</html>
```

| Value of `<sm-seo>` | Is |
|---|---|
| `title` | the title. The only one you have to give |
| `description` | one or two sentences, shown below the title |
| `image` | the picture that WhatsApp, Slack and others show with a link |
| `site` | the name of the whole site |
| `type` | what it is, such as `article` |
| `path` | the real address of the page, if there are several |
| `noindex` | keep this page out of search engines |

The address of the page is written as well, without what stands after the `?`. Error pages are kept out by themselves.

## Structured data

The second element above is JSON-LD, which tells search engines what a page is about. Write it as JSON, with values in the texts. The build checks that it is right,
and a value that is missing is left out.

## Sitemap

A route that returns a `Sitemap`:

```java SitemapController.java
@Controller
public class SitemapController {

    @Get("/sitemap.xml")
    Sitemap sitemap() {
        return new Sitemap()
                .add("/")
                .add("/shop", LocalDate.of(2027, 1, 31));
    }
}
```

`robots.txt` is a file in `static/`:

```text
User-agent: *
Sitemap: https://example.com/sitemap.xml
```

## A page that has moved

```java MovedController.java
@Controller
public class MovedController {

    @Get("/old-shop")
    Redirect shop() {
        return Redirect.permanent("/shop");
    }
}
```
