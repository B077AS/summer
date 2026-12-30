---
title: Settings
group: Reference
position: 900
description: Every line that application.properties understands, with its default, the values it takes and what it does.
---

These go into `src/main/resources/application.properties`, or into any of the other places from [Configuration](../start/configuration.md#which-value-wins).
You need very few of them: every one has a default, unless it says "required".

How values are written:

| Kind | Written as |
|---|---|
| a time | `500ms`, `30s`, `5m`, `2h`, `1d` |
| yes or no | `true` or `false` |
| a list | `a,b,c` |
| bytes | a plain number: `1048576` is 1 MB |
| a size | `500KB`, `20MB`, `10GB`, or a plain number |
| a file | a path, from the folder where the application starts |

Capitals, `-` and `_` do not matter: `server.max-body-bytes` and `server.maxBodyBytes` are the same.

## Application

| Setting | Default | Meaning |
|---|---|---|
| `summer.name` | none | the name of the application, shown at the start |
| `summer.banner` | `auto` | the logo at the start. `auto`: only in a terminal. `on`: always. `off`: never |
| `summer.profiles` | none | the [profiles](../start/configuration.md#profiles) that are on, such as `dev` or `dev,local` |
| `summer.config.import` | none | more files with settings. `optional:file:secrets.properties` may be missing, `classpath:more.properties` is in the jar |
| `summer.keep-alive` | `false` | keep running although there is no web server and no job |
| `summer.request-log` | `false` | one line in the log for each request, without what stands after the `?` |

## Log

| Setting | Default | Meaning |
|---|---|---|
| `log.colors` | `auto` | `auto`: colors in a terminal, none in a file. `on`: always. `off`: never |
| `log.colors.error` | `red` | the color of `ERROR` |
| `log.colors.warn` | `yellow` | the color of `WARN` |
| `log.colors.info` | `bright-blue` | the color of `INFO` |
| `log.colors.debug` | `green` | the color of `DEBUG` |
| `log.colors.trace` | `magenta` | the color of `TRACE` |
| `log.colors.logger` | `cyan` | the color of the class that writes |

The colors are `black`, `red`, `green`, `yellow`, `blue`, `magenta`, `cyan` and `white`. Each can be `bright-red`, `bold red` or `bold bright-red`. `none` is no color.

What is logged at all is not a setting: that stands in a [`logback.xml`](../start/logging.md#choose-what-is-logged-and-where).

## Server

| Setting | Default | Meaning |
|---|---|---|
| `server.port` | `8080` | the port. `0` takes any free one |
| `server.host` | none | the address to listen on. Without it, all of them. `127.0.0.1` is for this computer only |
| `server.enabled` | `true` | `false` starts everything but the server |
| `server.http2` | `true` | also speak HTTP/2 |
| `server.shutdown-grace` | `10s` | how long requests may finish when the application stops |
| `server.trusted-proxies` | none | proxies that speak the PROXY protocol: addresses or ranges such as `10.0.0.0/8`. Then **every** connection has to come from one of them |

A proxy that sends `X-Forwarded-For` is something else: see `web.forwarded.trusted`.

### Limits

Every limit has a value from the start, so that nobody can fill up your memory.

| Setting | Default | Meaning |
|---|---|---|
| `server.max-body-bytes` | `1048576` | the largest body of a request, 1 MB. For a single route there is [`@MaxBody`](web-annotations.md#maxbody) |
| `server.max-buffered-bytes` | a quarter of the memory | what the bodies of all requests may take together. One more is answered with 503 |
| `server.max-connections` | `10000` | connections at the same time |
| `server.max-connections-per-address` | none | connections from one address. An office may share one address, so there is no limit by itself |
| `server.max-request-line` | `8192` | bytes in the first line, so also the longest address |
| `server.max-header-bytes` | `16384` | bytes in the first line and all headers |
| `server.max-header-count` | `100` | how many headers |
| `server.max-pipeline` | `16` | requests that one connection may send before the first is answered |
| `server.max-concurrent-streams` | `100` | requests at the same time in one HTTP/2 connection |
| `server.max-message-bytes` | `1048576` | the largest WebSocket message that is accepted |
| `server.max-unsent-bytes` | `1048576` | what may wait for a slow WebSocket client before it is disconnected |
| `server.backlog` | `1024` | connections that may wait to be accepted |
| `server.loops` | one for four processors | threads that read from the network. Leave it, unless you measured |

### Timeouts

| Setting | Default | Meaning |
|---|---|---|
| `server.header-timeout` | `10s` | from the first byte of a request to the end of its headers |
| `server.body-timeout` | `30s` | from there to the end of the body. With `@MaxBody`, for each further 64 KB |
| `server.idle-timeout` | `60s` | how long an open connection may be silent |
| `server.write-timeout` | `30s` | how long a client may refuse to take the answer |

There is none for your own code: a route may take as long as it needs.

## HTTPS

Give either a keystore, or a certificate with its key.

| Setting | Default | Meaning |
|---|---|---|
| `server.tls.certificate` | none | a PEM file with the certificate and those above it, such as `fullchain.pem` |
| `server.tls.private-key` | none | the PEM file with its key, such as `privkey.pem` |
| `server.tls.keystore` | none | a keystore instead, `.p12` or `.jks` |
| `server.tls.keystore-password` | none | its password |
| `server.tls.plaintext` | `redirect` | what happens to plain HTTP. `redirect`: sent on to HTTPS. `reject`: answered with 403. `allow`: served |
| `server.tls.reload-interval` | `1m` | how often to look whether the files are new. A renewed certificate needs no restart |
| `server.tls.client-auth` | `none` | certificates of clients. `none`: not asked for. `want`: may be there. `need`: must be there |
| `server.tls.trust-certificates` | none | a PEM file with those who may sign the certificates of clients |
| `server.tls.truststore` | none | a keystore for the same |
| `server.tls.truststore-password` | none | its password |
| `server.tls.protocols` | `TLSv1.3,TLSv1.2` | the versions that are allowed |
| `server.tls.cipher-suites` | the safe ones | the cipher suites that are allowed, by their Java names |

```properties
server.port=443
server.tls.certificate=/etc/letsencrypt/live/example.com/fullchain.pem
server.tls.private-key=/etc/letsencrypt/live/example.com/privkey.pem
```

## Web

| Setting | Default | Meaning |
|---|---|---|
| `web.url` | none | the public address, such as `https://example.com`. Needed by `url()` in pages, by `<sm-seo>` and by `Sitemap` |
| `web.static.dir` | the folder `static` in the jar | where the static files are. A folder on disk, `classpath:static/blog`, or empty for none |
| `web.static.cache-control` | `no-cache` | the `Cache-Control` of static files. `no-cache` lets the browser keep them, and ask whether they changed |
| `web.spa` | `false` | the static files are a [React or Vue front end](../web/react-and-vue.md): they are public, and a browser that opens an address without a route gets `index.html` |
| `web.static.immutable` | with `web.spa`: `/assets/**`, else none | folders whose files never change under the same name: the browser keeps them for a year |
| `web.compression.enabled` | `false` | compress answers (static files are compressed without it). Leave it off for pages that show a secret next to what the visitor typed |
| `web.compression.min-size` | `1024` | do not compress less than this many bytes |
| `web.multipart.max-parts` | `100` | how many fields and files one form may have |
| `web.upload.dir` | the one of the system | where large uploads are until the route returns. The folder has to exist |
| `web.upload.max-total` | `10GB` | what they may take there together. One more is answered with 503 |
| `web.forwarded.trusted` | none | proxies in front of the application whose `X-Forwarded-*` headers count: `127.0.0.1`, or a range |
| `web.cors.origins` | none | other sites whose scripts may call you: `https://app.example.com`, several, or `*` |
| `web.cors.methods` | `GET,POST,PUT,PATCH,DELETE` | what they may do |
| `web.cors.headers` | `Content-Type,Authorization` | the headers they may send |
| `web.cors.credentials` | `false` | whether cookies come along, so that these sites may act for a logged-in user. Then `web.cors.origins` cannot be `*` |
| `web.cors.max-age` | `600` | the seconds a browser may remember this |

A name that starts with `web.` and is not here stops the start.

## Further sites

For every [`@Site`](web-annotations.md#site), `<name>` being its name. Give it a domain or a port.

| Setting | Default | Meaning |
|---|---|---|
| `server.sites.<name>.domain` | none | its host name, or several: `blog.example.com,blog.localhost` |
| `server.sites.<name>.port` | none | a port of its own |
| `server.sites.<name>.host` | that of the main site | the address for that port |
| `web.sites.<name>.url` | none | its public address |

All other `web.*` settings can be there as well, such as `web.sites.<name>.cors.origins`. What is not there is taken from the main site, except `url` and `static.dir`.

## JSON

| Setting | Default | Meaning |
|---|---|---|
| `json77.naming` | `as-is` | the names in the JSON. `firstName` is `first_name` with `snake-case`, `first-name` with `kebab-case`, `FirstName` with `pascal-case`, `firstname` with `lower-case`, `FIRST_NAME` with `screaming-snake-case` |
| `json77.include` | `always` | which fields are written. `non-null`: not those that are null. `non-empty`: also no empty texts and lists. `non-default`: also no `0` and `false` |
| `json77.pretty` | `false` | write it on many lines, for people |
| `json77.sort-keys` | `false` | write the fields in the order of the alphabet |
| `json77.html-safe` | `false` | write `<`, `>`, `&` and `'` as codes, for JSON inside HTML |
| `json77.longs-as-strings` | `false` | write `long` as text, because JavaScript rounds large numbers |
| `json77.include-getters` | `false` | also write getters that have no field |
| `json77.date-style` | `iso` | how a moment is written. `iso`: `2027-01-31T10:15:30Z`. `epoch-seconds` or `epoch-millis`: a number |
| `json77.time-zone` | `Z` | the zone of a time that comes without one, such as `Europe/Rome`. `Z` is UTC |
| `json77.lenient-dates` | `false` | also read other ways to write a date |
| `json77.fail-on-unknown` | `false` | refuse a field that the class does not have |
| `json77.fail-on-missing` | `false` | refuse a record when a field is not there, unless it is `Optional` |
| `json77.coerce-scalars` | `false` | also read `"5"` as a number and `"true"` as a boolean |
| `json77.case-insensitive-enums` | `false` | also read `"red"` for `RED` |
| `json77.unknown-enum-as-null` | `false` | read an unknown enum value as null, and do not refuse it |
| `json77.check-constraints` | `false` | check the Jakarta annotations too, such as `@NotBlank` |
| `json77.gson-expose-only` | `false` | only fields with Gson's `@Expose` |
| `json77.syntax` | `strict` | what is read. `strict`: JSON. `jsonc`: also comments. `json5`: JSON5 |
| `json77.duplicate-keys` | `reject` | a field that is there twice. `reject`: refused. `first-wins` or `last-wins`: one of them counts |
| `json77.limits.max-depth` | `256` | how deep objects and lists may be in each other, at most 2000 |
| `json77.limits.max-document-length` | `16000000` | characters in all |
| `json77.limits.max-string-length` | `8000000` | characters in one text |
| `json77.limits.max-name-length` | `16384` | characters in the name of a field |
| `json77.limits.max-number-length` | `1000` | digits in a number |
| `json77.limits.max-number-exponent` | `10000` | the exponent of a number |
| `json77.limits.max-entries` | `1000000` | fields in one object, or elements in one list |
| `json77.limits.max-values` | `2000000` | values in all |

With [Jackson or Gson](../web/json.md#jackson) these have no effect.

## Database

| Setting | Default | Meaning |
|---|---|---|
| `db.url` | required | where it is: `jdbc:postgresql://localhost/app`. Also `jdbc:mysql:`, `jdbc:mariadb:`, `jdbc:sqlite:` and `jdbc:h2:` |
| `db.user` | none | the user |
| `db.password` | none | the password |
| `db.schema` | `check` | what happens when the tables do not fit your classes. `check`: write down what is missing and do not start. `apply`: change the tables. `off`: do not look |
| `db.schema-drop` | `false` | with `apply`: also remove columns and tables that your classes no longer have, **with their data** |
| `db.changes` | `db/changes` | where your own SQL files are: in `src/main/resources`, or a folder on disk |
| `db.schema-lock-timeout` | `2s` | with `apply`: how long a change of a table waits for a lock before it steps back and tries again. `0s`: as long as the database waits |
| `db.pending` | `db/pending.sql` | the file where `check` writes what is missing |
| `db.pool.size` | `10` | connections at the same time |
| `db.pool.wait` | `5s` | how long to wait for a free one |
| `db.pool.lifetime` | `30m` | how old a connection may get |
| `db.pools.<name>` | none | a second group of connections to the same database, with this many: `db.pools.reports=2`, for `@Tx(pool = "reports")` |
| `db.query.timeout` | `0s` | how long one statement may take. `0s` is without a limit |

For each of the [`@Databases`](data-annotations.md#databases) the same names have its name in the middle: `db.blog.url`, `db.blog.pool.size`.

## Redis

| Setting | Default | Meaning |
|---|---|---|
| `redis.url` | required | where it is: `redis://localhost:6379`, or `rediss://` with encryption. A number after it, such as `/2`, is the database in it. With [Sentinel](../data/redis.md#sentinel), `redis-sentinel://host,host,host/name`. With [Cluster](../data/redis.md#cluster), `redis-cluster://host,host,host` |
| `redis.user` | none | the user, if there is another one than `default` |
| `redis.password` | none | the password |
| `redis.sentinel.user` | none | the user for the Sentinels, if they ask for another one than `default` |
| `redis.sentinel.password` | none | the password of the Sentinels. It is not that of Redis |
| `redis.timeout` | `2s` | how long to wait for an answer, and for a connection |
| `redis.prefix` | none | stands before every key, so that several applications can share one Redis |
| `redis.max-value` | `1MB` | how large one value may be, from `256KB` to `64MB` |
| `redis.trust-certificates` | none | a PEM file with the certificates to trust, if it is not one that everybody knows |
| `redis.allow-plaintext` | `false` | `true`: send the password to another machine without encryption |

For each of the [`@RedisServers`](redis-annotations.md#redisservers) the same names have its name in the middle: `redis.cache.url`, `redis.cache.password`.

## Cache

For [`@Cached`](core-annotations.md#cached).

| Setting | Default | Meaning |
|---|---|---|
| `cache.store` | `memory` | where results are kept. `memory`: on each server by itself. `redis`: shared by all, with a copy on each. Or the name of one of the `@RedisServers` |
| `cache.enabled` | `true` | `false`: nothing is kept, and the methods always run |

## Scheduler

| Setting | Default | Meaning |
|---|---|---|
| `scheduler.store` | `memory` | where jobs are kept. `memory`: gone after a restart. `database`: they survive, and several servers share them. Or the name of one of the `@Databases` |
| `scheduler.zone` | that of the computer | the time zone of all times, such as `Europe/Rome` |
| `scheduler.max-running` | `100` | how many jobs may run at the same time |
| `scheduler.shutdown-wait` | `30s` | how long running jobs may finish when the application stops |
| `scheduler.poll` | `5s` | how often to look for jobs that another server has added |
| `scheduler.lease` | `1m` | how long after a server has died another one takes over its jobs |
| `scheduler.pool` | none | the name of one of `db.pools.*`, so that jobs have connections of their own |
| `scheduler.jdbc.create-tables` | `true` | make the table `summer_jobs` when it is not there |
| `scheduler.manual` | `false` | for tests: nothing runs until the test moves the time on with `jobs.advance(...)` |
| `scheduler.jobs.<name>.schedule` | that in the code | another schedule for one job |
| `scheduler.jobs.<name>.enabled` | `true` | `false` switches one job off |

A schedule is written like this:

```properties
scheduler.jobs.sync.schedule=every 10m
scheduler.jobs.sync-office.schedule=every 15m between 08:00-20:00 on mon,tue,wed
scheduler.jobs.backup.schedule=daily 03:00,15:00
scheduler.jobs.report.schedule=weekly mon,fri 09:00 in Europe/Rome
scheduler.jobs.close.schedule=monthly last 23:00 except holidays
scheduler.jobs.special.schedule=cron 0 30 2 ? * MON#1
```

## Events

For events that are [`@Shared`](core-annotations.md#shared).

| Setting | Default | Meaning |
|---|---|---|
| `events.store` | `memory` | who hears them. `memory`: only this server. `database` or `redis`: all servers with the same one. Or the name of one of the `@Databases` or `@RedisServers` |
| `events.poll` | `250ms` | how often to look for those of other servers in the database. PostgreSQL says by itself when there is one, on a connection of its own, and is asked every 5 seconds only to be sure. Redis says it too, and is not asked |
| `events.jdbc.create-tables` | `true` | make the table `summer_events` when it is not there |
| `stomp.shared` | `false` | `true`: what `stomp.send` sends reaches the clients of all servers. Needs `events.store` |

## Security

| Setting | Default | Meaning |
|---|---|---|
| `security.default` | `login` | what a route needs that says nothing. `login`: a login. `public`: nothing |
| `security.store` | `memory` | where sessions, refresh tokens, wrong logins, password resets and limits are kept. `memory`: gone after a restart. `database` or `redis`: kept, and shared by several servers. Or the name of one of the `@Databases` or `@RedisServers`. Second factors are in the database with `redis` too |
| `security.jdbc.create-tables` | `true` | make the `summer_*` tables when they are not there |
| `security.require-https` | `true` | take passwords, keys and cookies only over HTTPS. `localhost` works without |
| `security.trusted-origins` | none | other sites whose forms and scripts may act for a logged-in user |
| `security.strict-paths` | `true` | refuse addresses with hidden slashes and double encoding |
| `security.socket.recheck` | `1m` | how often to check that the user of an open WebSocket may still be there. After a logout it is checked at once: on this server, and with `events.store=database` on all |
| `security.users.cache` | `0s` | how long a user is remembered. `0s` reads them again for every request |
| `security.audit.log` | `true` | write logins, wrong logins and refusals to the log |
| `security.headers` | `true` | send the usual security headers |
| `security.headers.csp` | `object-src 'none'; base-uri 'none'; frame-ancestors 'none'` | the `Content-Security-Policy` |
| `security.headers.hsts` | `max-age=31536000; includeSubDomains` | the `Strict-Transport-Security`, sent over HTTPS. Empty sends none |

### Login and sessions

| Setting | Default | Meaning |
|---|---|---|
| `security.login.page` | `/login` | your login page |
| `security.login.attempts` | `5` | wrong passwords in 15 minutes, for one login from one address. From many addresses it is 20 times as many |
| `security.login.bcrypt` | `true` | whether some passwords may be stored with bcrypt. `false` makes a wrong login quicker if none are |
| `security.session.idle` | `30m` | logged out after this long without a request |
| `security.session.lifetime` | `12h` | logged out after this long in any case |
| `security.session.remember` | `30d` | how long "stay logged in" lasts |
| `security.session.max-per-user` | `50` | logins of one user at the same time. One more ends the oldest |
| `security.session.secure-cookie` | `true` | send the cookie over HTTPS only |
| `security.reset.lifetime` | `15m` | how long a link for a new password works |

### Second factor

| Setting | Default | Meaning |
|---|---|---|
| `security.totp.key` | none | required with `Totp`. 32 random bytes that encrypt what is stored: `openssl rand -base64 32` |
| `security.totp.issuer` | `Summer` | the name that the authenticator app shows |
| `security.totp.required` | `false` | everybody has to have one |
| `security.totp.enrol-page` | `/2fa` | the page where those without one are sent |
| `security.totp.enrol-paths` | `/2fa,/2fa/setup,/2fa/confirm` | what they can reach until they have one |

### Keys, Basic and tokens

| Setting | Default | Meaning |
|---|---|---|
| `security.api-keys.header` | `X-API-Key` | the header with the key |
| `security.basic.cache` | `5m` | how long a right password is remembered, since checking one is slow on purpose. `0s` never |
| `security.jwt.algorithm` | `HS256` | how tokens are signed: `HS256` with a secret, or `RS256`, `ES256` or `EdDSA` with a pair of keys |
| `security.jwt.secret` | none | for `HS256`: at least 32 characters of random text. Without it a new one is made at each start, and that ends all access tokens |
| `security.jwt.private-key` | none | for the others: a PEM file. Leave it out in an application that only checks tokens |
| `security.jwt.public-key` | none | for the others: a PEM file |
| `security.jwt.issuer` | `summer` | who issues the tokens |
| `security.jwt.audience` | none | whom they are for |
| `security.jwt.access-lifetime` | `5m` | how long an access token works |
| `security.jwt.refresh-lifetime` | `30d` | how long a refresh token works |

### Tokens from somebody else

For `TrustedIssuer`: Keycloak, Auth0 and the like.

| Setting | Default | Meaning |
|---|---|---|
| `security.issuer.url` | none | required. The address of the issuer, exactly as in its tokens |
| `security.issuer.audience` | none | required. The name of your application there |
| `security.issuer.roles-claim` | none | where the roles are in the token, such as `realm_access.roles` |
| `security.issuer.algorithms` | `RS256,ES256,EdDSA` | the signatures to accept |
| `security.issuer.jwks` | none | the address of the keys, if the issuer does not say it itself |
| `security.issuer.refresh` | `10m` | how often to read the keys again |
| `security.issuer.pause` | `30s` | the shortest time between two reads because of an unknown key |
| `security.issuer.max-stale` | `24h` | how long old keys count when the issuer does not answer |

### Log in with somebody else

For `OpenIdLogin`: "Log in with Google" and the like.

| Setting | Default | Meaning |
|---|---|---|
| `security.openid.issuer` | none | required. The address of the provider |
| `security.openid.client-id` | none | required. The name of your application there |
| `security.openid.client-secret` | none | its password, if the provider gave you one |
| `security.openid.redirect-uri` | none | `https://` your site `/login/openid/callback`. Only on `localhost` you can leave it out |
| `security.openid.scope` | `openid profile email` | what to ask the provider for |

## Mail

| Setting | Default | Meaning |
|---|---|---|
| `mail.host` | none | the mail server. Required, unless one of the next two is set |
| `mail.folder` | none | send nothing, and write each message into this folder |
| `mail.capture` | `false` | send nothing, and keep the messages for a test |
| `mail.port` | depends | 587 for `starttls`, 465 for `tls`, 25 for `none` |
| `mail.security` | `starttls` | `starttls`: encrypted after the first words. `tls`: from the start, and the default with port 465. `none`: not at all |
| `mail.user` | none | the user at the server |
| `mail.password` | none | the password |
| `mail.from` | none | who the mail is from, unless the message says it: `Shop <hello@example.com>` |
| `mail.hello` | the name of the computer | how the application introduces itself to the server |
| `mail.timeout` | `30s` | how long connecting, or handing over one whole message, may take. Raise it for large attachments on a slow line |
| `mail.connections` | `4` | connections to the server at the same time |
| `mail.trust-certificates` | none | a PEM file, for a server whose certificate is your own |
| `mail.dkim.domain` | none | sign the messages for this domain. The three go together |
| `mail.dkim.selector` | none | the name of the key in the DNS |
| `mail.dkim.key` | none | the PEM file with the private key |

## Pages

| Setting | Default | Meaning |
|---|---|---|
| `pages.zone` | that of the computer | the time zone in which pages show dates |
| `pages.dev` | `false` | reload the browser when the application starts again. `mvn summer:dev` sets it |

## Health and metrics

With `Monitor.class` from `summer-monitor`: see [Health and metrics](../live/health-and-metrics.md).

| Setting | Default | Meaning |
|---|---|---|
| `health.timeout` | `5s` | a check that takes longer has failed |
| `health.cache` | `1s` | how long an answer is good. However many ask, the checks run once in that time |
| `metrics.token` | none | who sends it as `Authorization: Bearer ...` may read `/metrics`. At least 16 characters |
| `metrics.open` | `false` | everybody may read `/metrics` |

## API description

| Setting | Default | Meaning |
|---|---|---|
| `openapi.enabled` | `true` | `false` switches `/docs` and `/openapi.json` off, for example in production |
| `openapi.title` | none | the title. Without it, the one from the code |
| `openapi.version` | none | the version of your API |
