# Changelog

All published versions of Summer, newest first. Every module has the same version number. Summer is early software (version 0.x): things can still change
between versions, and this file says when they do.

## Unreleased

- **Errors in your own JSON.** A `@Catch` method for `HttpError` writes every error of a route in your shape, what Summer throws and what your other methods
  translate to. `Retry-After` and the other headers of an error are sent although you write the body. An API client is passed on past a method that returns
  a page. The API description shows your records, and no longer fails the build with a method for `HttpError`. The guides have a page about errors.
- **Changed:** an exception that nothing catches is answered with `{"status":500,"detail":"something went wrong"}`, not with plain text.
- **Changes to tables that are in use.** A change waits 2 seconds for a lock (`db.schema-lock-timeout`), then steps back and tries again, so that it
  does not hold up everyone behind it. On PostgreSQL, a new `@Index` or `@Unique` on a table with rows is built `concurrently`, and your SQL files may
  use `create index concurrently`.
- **Your SQL files** go into `src/main/resources/db/changes` and are part of the jar; before, the folder had to be copied to the server. `db.changes`
  can still name a folder on disk. Move the files of a `db` folder beside your `pom.xml` to the resources, so that they are in the jar.
  They are also safer:
  - A file that has run and was changed since stops the start. Comments, spacing and line endings do not count. A renamed file does not run again.
  - On MySQL, MariaDB and H2, a file that fails goes on with the statement that failed at the next start. It ran from the top before.
  - `-- only for existing data` as the first line skips a file on a new database.
  - Triggers and procedures with `begin ... end` are no longer cut apart at their semicolons. A byte order mark, which some Windows editors write, is no longer an error.
  - `summer_changes` gets two columns by itself at the first start.
- **Renamed:** `@Start` is now `@Setup`, and `@Stop` is now `@Teardown`. Change the annotations and their imports.
- **`Started`**, an event for what needs a running application: `@On void ready(Started event)`.
- The web server opens its port only when every `@Setup` has run, so `server.port()` is empty during `@Setup`. Jobs start after it.
- Stopping an application while it is still starting runs the `@Teardown` methods too.
- **`summer-redis`**, for Redis 8.4 and Valkey 9.2 or newer. `redis.values("cart", Cart.class, Duration.ofDays(7))` keeps your records, and `update` changes them
  without losing what another server does at the same moment. There are also counters, sets, rankings, locks, and any command with `redis.run`. It is an own
  client without further libraries. `security.store`, `events.store` and `cache.store` can be `redis`.
  It works with Redis Sentinel (`redis.url=redis-sentinel://host,host,host/name`) and with Redis Cluster (`redis-cluster://host,host,host`).
- **`@Cached("10m")`** keeps what a method returns, and **`@Forgets`** loads it again when something has changed. In memory, or shared by all servers with
  `cache.store=redis`.
- **React and Vue front ends:** with `web.spa=true` the static files are the front end: they are public, and a browser that opens one of its
  addresses gets `index.html`. Files under `web.static.immutable` (`/assets/**` with `web.spa`) are kept by the browser for a year.
- **Static files are compressed**, with `name.br` or `name.gz` beside a file if the build made them, else compressed once by the server.
- Behind a proxy that changes `Host`, a request from the application's own pages was taken for one from another site. What the browser says in
  `Sec-Fetch-Site` counts now.
- **Security:** Logback 1.6.10 instead of 1.5.38, which had CVE-2026-19880, CVE-2026-104721 and WS-2026-0188. They need a `SiftingAppender` or a
  socket receiver, and Summer sets up neither, but an own `logback.xml` could. SLF4J is 2.0.20.
- **htmx 4.0.2** instead of 2.0.6, in `/summer/htmx.js`. What an application may have to change:
  - An attribute no longer counts for the elements inside: write `hx-target:inherited="#list"` on the outer one.
  - `hx-delete` no longer sends the form around it: add `hx-include="closest form"`.
  - `hx-disable` around content that is not trusted becomes `hx-ignore`: `hx-disable` now switches elements off while a request runs. Without a value it fails the build.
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
