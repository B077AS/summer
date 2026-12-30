---
title: On a server
group: Going live
position: 620
description: HTTPS, a proxy in front, the log, limits, several servers, and a list to go through before you go live.
---

## HTTPS

Without a proxy, the application does it itself. Give it the certificate and the key, as Let's Encrypt makes them:

```properties
server.port=443
server.tls.certificate=/etc/letsencrypt/live/example.com/fullchain.pem
server.tls.private-key=/etc/letsencrypt/live/example.com/privkey.pem
```

A new certificate is noticed within a minute, without a restart. Whoever comes with plain HTTP to this port is sent on to HTTPS. All values are in the
[settings](../reference/settings.md#https).

## Behind a proxy

Often nginx, Caddy or a load balancer is in front and does HTTPS. Then every request seems to come from that proxy, and without HTTPS. Tell Summer whom it can believe:

```properties
server.host=127.0.0.1
web.forwarded.trusted=127.0.0.1
```

`X-Forwarded-For` and `X-Forwarded-Proto` count from there, and from nobody else. Without this, logins are refused because they seem to come without HTTPS, and `@Limit` takes all
visitors for one.

```text nginx
location / {
    proxy_pass http://127.0.0.1:8080;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;

    # for WebSockets
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
}
```

## The log

It goes to the console, from `INFO` on. In a container or under systemd that is all you need: they collect it.

To write to a file, a new one each day, or to have more from one class, put a `logback.xml` into `src/main/resources`. The page about [logging](../start/logging.md#choose-what-is-logged-and-where) has it
ready to copy, and says how to have [one line for each request](../start/logging.md#requests).

## Stop and start

`Ctrl+C`, `kill` and `docker stop` end the application in order. Running jobs get 30 seconds to end, then the web server takes no new requests and gives those that are running 10 seconds, and `@Teardown` methods clean up. This is so while the application is still starting, too. See [what the stop does](../start/application.md#what-the-stop-does).

Is it well? With `summer-monitor`, your load balancer can ask `/health`: see [Health and metrics](health-and-metrics.md).

On Linux, systemd starts it again after a crash or a reboot:

```text /etc/systemd/system/my-app.service
[Unit]
Description=My application
After=network.target

[Service]
User=myapp
WorkingDirectory=/opt/my-app
EnvironmentFile=/opt/my-app/secrets.env
ExecStart=/usr/bin/java -jar my-app.jar
Restart=always

[Install]
WantedBy=multi-user.target
```

## Several servers

Put a load balancer in front, and what they have to share into the database:

```properties
security.store=database
scheduler.store=database
events.store=database
```

Now a login counts on all of them, a limit is counted together, each job runs on one of them, and an event that is [`@Shared`](../reference/core-annotations.md#shared) reaches
all of them. The tables are made by themselves.

If you have [Redis](../data/redis.md), `security.store`, `events.store` and `cache.store` can be `redis`. Then a request with a login does not ask the database for its session, and results of
[`@Cached`](../data/caching.md) methods are shared. Jobs stay in the database.

A WebSocket is connected to one server. To reach the clients of the others too, [publish a shared event](../web/live-updates.md#several-servers).

What stays on each server alone is everything that you keep in a field.

## Limits

Every limit has a value from the start: for the size of a request, for the time it may take, for the number of connections. You find them in the [settings](../reference/settings.md#limits). Raise
one only when you need it. For uploads, set it on the one route that takes them: [`@MaxBody`](../web/forms-and-files.md#large-files).

Two have none by themselves, because only you can know: how long a query may take, `db.query.timeout`, and how many connections one address may have, `server.max-connections-per-address`.

## Before you go live

- Passwords and keys are not in Git, but in environment variables or in a file of their own.
- HTTPS works, and `security.require-https` is not switched off.
- With a proxy: `web.forwarded.trusted` is set.
- `security.store=database`, if a restart should not log everybody out.
- `scheduler.store=database`, if a job must not get lost.
- You know which routes are open. A [test](../security/permissions.md#check-it-in-a-test) can tell you.
- `/docs` is closed or off, unless everybody may see your API.
- `db.schema` is what you want, and there is a backup of the database. Try once to bring it back.
- [Your SQL files](../data/changing-tables.md#your-own-sql), if you have any, are on the server: the folder `db/changes` is not inside the jar.
- `pages.dev` is not set.
- Somebody sees it when something breaks: read the log, watch the [metrics](health-and-metrics.md), or listen to `JobFailed` and `SecurityEvent`.
