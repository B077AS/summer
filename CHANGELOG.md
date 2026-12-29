# Changelog

All published versions of Summer, newest first. Every module has the same version number. Summer is early software (version 0.x): things can still change
between versions, and this file says when they do.

## Unreleased

- **`summer-redis`**, for Redis 8.4 and Valkey 9.2 or newer. `redis.values("cart", Cart.class, Duration.ofDays(7))` keeps your records, and `update` changes them
  without losing what another server does at the same moment. There are also counters, sets, rankings, locks, and any command with `redis.run`. It is an own
  client without further libraries. `security.store`, `events.store` and `cache.store` can be `redis`.
  It works with Redis Sentinel: `redis.url=redis-sentinel://host,host,host/name`.
- **`@Cached("10m")`** keeps what a method returns, and **`@Forgets`** loads it again when something has changed. In memory, or shared by all servers with
  `cache.store=redis`.
- **Security:** Logback 1.6.10 instead of 1.5.38, which had CVE-2026-19880, CVE-2026-104721 and WS-2026-0188. They need a `SiftingAppender` or a
  socket receiver, and Summer sets up neither, but an own `logback.xml` could. SLF4J is 2.0.20.
- **htmx 4.0.2** instead of 2.0.6, in `/summer/htmx.js`. What an application may have to change:
  - An attribute no longer counts for the elements inside: write `hx-target:inherited="#list"` on the outer one.
  - `hx-delete` no longer sends the form around it: add `hx-include="closest form"`.
  - Events have new names, such as `htmx:after:swap` for `htmx:afterSwap`. The htmx site lists them all.
  - The header `HX-Target` is `section#notes`, not `notes`. An own copy of htmx 2 gets whole pages instead of fragments.
  - "Back" loads the page again. As before, an answer with an error status changes nothing on the page.
- A value in `hx-config`, `hx-status:...`, `hx-boost`, or in any `hx-` attribute with a suffix that could run as code fails the build. A value in
  `hx-confirm` is always shown as text.
- `mvn package` compiles everything again with the newer Maven compiler plugins too. With 3.15 and later, a second build left out the classes
  of the pages.
- When the login has expired, a `GET` from htmx or a window (`sm-modal`) leads the browser to the login page, and after it
  back to the page the visitor was on, with `FormLogin` and `OpenIdLogin`. Before, the login page was put into the part of the page that was asked for,
  and a window only said that it did not work.
- With `GsonCodec`, an `Optional` of a record that is not in the body is empty. It was `null`.
- The newest Maven plugins in `summer-app`.

## 0.1.0

The first version. The modules are listed in the [README](README.md#modules).
