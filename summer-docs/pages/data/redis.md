---
title: Redis
group: Data
position: 350
description: Carts, counters, rankings and locks that all your servers share, and Redis as the place for sessions, caches and events.
---

Redis keeps data in memory and answers in a fraction of a millisecond. Use it for what is asked for all the time, or what several servers share for a while. What must never
get lost belongs in a [database](tables-and-queries.md).

## Start

```xml pom.xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-redis</artifactId>
</dependency>
```

```java Modules.java
@Use({
        Redis.class
})
public class Modules {
}
```

```properties
redis.url=redis://localhost:6379
```

It works with **Redis 8.4 or newer** and **Valkey 9.2 or newer**. An older one is refused at the start. To have one on your computer:

```shell
docker run -p 6379:6379 redis:8
```

## Keep a value

Say once what you keep: its name, its type, and how long.

```java Cart.java
public record Cart(List<String> items) {

    static Cart empty() {
        return new Cart(List.of());
    }

    Cart with(String item) {
        List<String> more = new ArrayList<>(items);
        more.add(item);
        return new Cart(more);
    }
}
```

```java Carts.java
@Component
public class Carts {
    private final Values<Cart> carts;

    public Carts(Redis redis) {
        this.carts = redis.values("cart", Cart.class, Duration.ofDays(7));
    }

    public Cart of(long user) {
        return carts.get(user).orElseGet(Cart::empty);
    }

    public Cart add(long user, String item) {
        return carts.update(user, Cart::empty, cart -> cart.with(item));
    }

    public void checkout(long user) {
        carts.take(user).ifPresent(cart -> System.out.println("sold " + cart.items()));
    }
}
```

The cart of user 17 is in Redis as `cart:17`, as JSON. Seven days after the last change it is gone. For something that stays, write `Redis.FOREVER`.

| Method | Does |
|---|---|
| `get(key)`, `has(key)` | reads it, or only asks whether it is there |
| `getAll(keys)` | reads many with one question |
| `put(key, value)` | writes it, whatever was there |
| `putIfAbsent(key, value)` | writes it if there is none, and says whether it did |
| `update(key, first, change)` | changes it, without losing what others change at the same moment |
| `take(key)` | removes it and returns it. Of several that try, one gets it |
| `remove(key)` | removes it |

> [!TIP]
> Do not write `get`, change the value and `put` it. If two servers do that at once, one change is lost. `update` notices, and does it again with the new value. So the function you give
> it may run more than once: let it only make the new value.

A key is a text, a whole number, a UUID, an enum or a date.

## Count

```java Views.java
@Component
public class Views {
    private final Counters views;

    public Views(Redis redis) {
        this.views = redis.counters("views", Duration.ofDays(1));
    }

    public long seen(String page) {
        return views.add(page);
    }
}
```

`add(key)` returns the new number, and no two callers get the same one. `add(key, 5)` adds more, `get(key)` reads, `reset(key)` begins at 0. Here, a count begins again a day after the first one.

To limit how often somebody may call a route, use [`@Limit`](../reference/security-annotations.md#limit).

## Sets and rankings

```java Game.java
@Component
public class Game {
    private final Sets online;
    private final Rankings best;

    public Game(Redis redis) {
        this.online = redis.sets("online", Duration.ofHours(1));
        this.best = redis.rankings("best", Redis.FOREVER);
    }

    public void join(String room, String player) {
        online.add(room, player);
    }

    public void won(String room, String player) {
        best.add(room, player, 10);
    }

    public List<Rankings.Ranked> top(String room) {
        return best.top(room, 3);
    }
}
```

| `Sets` | `Rankings` |
|---|---|
| `add(key, member)`, `remove(key, member)` | `put(key, member, score)`, `remove(key, member)` |
| `has(key, member)` | `add(key, member, more)`: adds to the score, and returns it |
| `all(key)`, `size(key)` | `top(key, n)`: the highest first |
| `clear(key)` | `place(key, member)`: 1 is the best. `score(key, member)`, `size(key)`, `clear(key)` |

## One at a time

A lock counts on all servers:

```java Invoices.java
@Component
public class Invoices {
    private final Locks locks;

    public Invoices(Redis redis) {
        this.locks = redis.locks("invoices", Duration.ofMinutes(5));
    }

    public void month(String month) {
        boolean done = locks.run(month, () -> System.out.println("writing the invoices of " + month));
        if (!done) {
            System.out.println("somebody is at it already");
        }
    }
}
```

`run(key, Duration.ofSeconds(10), work)` waits for the lock for that long.

After the five minutes the lock is free again, even if the work is not done, because a server can die with it. So a lock saves double work, but proves nothing. Where doing something twice
would be wrong, let the database decide, with [`@Unique`](../reference/data-annotations.md#unique) or `@Version`.

To run something at a certain time on one of the servers, use a [job](../jobs/jobs.md).

## Any command

```java Shops.java
@Component
@RequiredArgsConstructor
public class Shops {
    private final Redis redis;

    public void open(String name, double longitude, double latitude) {
        redis.run("GEOADD", redis.key("shops"), longitude, latitude, name);
    }

    public void sell(String product) {
        redis.atomic(all -> {
            all.run("DECR", redis.key("left:" + product));
            all.run("RPUSH", redis.key("sold"), product);
        });
    }
}
```

Each argument arrives as it is: what a user typed can never become a command. `atomic` sends all of them together, and nobody sees one without the other.

All threads share one connection. That makes it fast, so commands that would block it for the others, such as `BLPOP` or `SUBSCRIBE`, are refused.

## In a transaction

Redis knows nothing of [`@Tx`](transactions.md). What you do there stays, even if the transaction is taken back. To wait for it:

```java Orders.java
@Component
@RequiredArgsConstructor
public class Orders {
    private final Views views;

    @Tx
    public void order(String product) {
        Transaction.afterCommit(() -> views.seen(product));
    }
}
```

`@Forgets` does this by itself.

## Redis for the rest of Summer

| Setting | What is then in Redis |
|---|---|
| `cache.store=redis` | what [`@Cached`](caching.md#several-servers) methods return |
| `security.store=redis` | sessions, refresh tokens, wrong logins, password resets and the counts of `@Limit` |
| `events.store=redis` | [`@Shared`](../reference/core-annotations.md#shared) events on their way to the other servers |

Jobs and second factors stay in the database: they must not get lost.

> [!WARNING]
> With `security.store=redis`, nobody can log in or stay logged in while Redis is away: every request that needs a login is answered with 503. If Redis starts again without its data,
> everybody has to log in again.

A full Redis drops something, if `maxmemory-policy` lets it. For a cache that is right, for sessions it is not. The log warns you at the start. Then use two servers.

## Sentinel

One server can die. With replicas that copy it, and Redis Sentinel watching them, another one takes over. Name the Sentinels instead of the server:

```properties
redis.url=redis-sentinel://sentinel1:26379,sentinel2:26379,sentinel3:26379/mymaster
redis.password=${REDIS_PASSWORD}
redis.sentinel.password=${SENTINEL_PASSWORD}
```

`mymaster` is the name that follows `sentinel monitor` in the settings of Sentinel. List all your Sentinels: only those are asked. The port is 26379 if you leave it out, a database goes after the name
(`/mymaster/2`), and `rediss-sentinel://` is encrypted.

Your code stays as it is. Values, counters, locks, sessions, caches and events go to the new primary, and are told by it what changed.

| What happens | What your application sees |
|---|---|
| The primary dies or stops answering | Commands fail until Sentinel has a new one. How long that takes is `down-after-milliseconds` of Sentinel, 30 seconds if you do not set it |
| Sentinel is told to fail over, as for maintenance | Commands wait about a second, then run on the new primary |
| One Sentinel is down, or behind | Nothing. All are asked at once, and the newest answer counts |

When the primary changes, the results that [`@Cached`](caching.md) kept in Redis are loaded again.

> [!WARNING]
> Redis answers before the replicas have a change. So what a primary took just before it died can be missing on the new one. With `security.store=redis` that can bring back a session that was
> logged out a moment before. `min-replicas-to-write 1` and `min-replicas-max-lag 10` on your Redis servers keep this short.

If you give Sentinel users of its own, the one for your application needs:

```text
ACL SETUSER app on >password +auth +hello +ping +subscribe +sentinel|master +sentinel|get-master-addr-by-name &+failover-state-send-slaveof-noone &+promoted-slave &+switch-master
```

Sentinel tells your application the address of the primary as it sees it. So:

- Your application must be able to reach that address. In Docker, set `replica-announce-ip` and `sentinel announce-ip`.
- With encryption, the certificate of each server must have that address in it. To use names instead of numbers, set `sentinel resolve-hostnames yes` and `sentinel announce-hostnames yes`.

## Cluster

A Redis Cluster spreads the keys over several primaries, each with its own replicas. Use it when one server is not enough for your data or your traffic. Name a few of its
servers:

```properties
redis.url=redis-cluster://redis1:6379,redis2:6379,redis3:6379
redis.password=${REDIS_PASSWORD}
```

Your application asks them for the others, so these only have to be there at the start. The port is 6379 if you leave it out, `rediss-cluster://` is encrypted, and a Cluster has
no numbered databases.

Your code stays as it is. Values, counters, sets, rankings, locks, sessions, caches and events each find their server, and follow when the Cluster changes. Only commands you
write yourself have two rules.

**What belongs together needs a shared name in braces.** Redis puts a key on a server by the text in braces, if there is one. `atomic`, and commands with several keys such as
`SINTER`, work only on keys that are together:

```java Sales.java
@Component
@RequiredArgsConstructor
public class Sales {
    private final Redis redis;

    public void sell(String product) {
        redis.atomic(all -> {
            all.run("DECR", redis.key("left:{" + product + "}"));
            all.run("RPUSH", redis.key("sold:{" + product + "}"), product);
        });
    }
}
```

**A command without a key is refused.** `KEYS`, `SCAN`, `DBSIZE` or `FLUSHDB` would reach only one of the servers and answer for a part of the data. `PING`, `TIME` and
`PUBLISH` are fine.

| What happens | What your application sees |
|---|---|
| A primary dies or stops answering | Commands for its keys fail until a replica takes over. How long that takes is `cluster-node-timeout` of Redis, 15 seconds if you do not set it |
| The other primaries, meanwhile | They go on. At the moment of the takeover they wait about a second, unless your servers have `cluster-require-full-coverage no` |
| A replica is told to take over, as for maintenance | Commands for its keys wait about a tenth of a second |
| Keys move to another server, as when you add one | Commands follow them. A block whose keys are moving waits until they have arrived |

> [!WARNING]
> As with Sentinel, what a primary took just before it died can be missing on the new one. A user's sessions and the list of them can be on different servers, so a login made
> in that instant may be one that "log out everywhere" no longer reaches. It still ends when its time is over.

The Cluster tells your application the addresses of its servers. So:

- Your application must be able to reach them. In Docker, set `cluster-announce-ip`, or `cluster-announce-hostname` with `cluster-preferred-endpoint-type hostname`.
- With encryption, the certificate of each server must have that address or name in it.
- Without encryption, your password only goes to another machine with `redis.allow-plaintext=true`.

A user that may only do certain things also needs `+command +cluster|info +cluster|shards +asking`.

## Several servers

```java Shop.java
@App
@Use(Modules.class)
@RedisServers("cache")
public class Shop {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```properties
redis.url=redis://localhost:6379
redis.cache.url=redis://localhost:6380
cache.store=cache
security.store=redis
```

Every `redis.*` setting exists for the second one too, with its name in the middle. A constructor parameter `Redis cache` is that one, and `Redis redis` the main one.

If several applications use one Redis, give each its own `redis.prefix`, such as `shop:`.

## Over the network

```properties
redis.url=rediss://redis.example.com:6379
redis.user=shop
redis.password=${REDIS_PASSWORD}
```

`rediss`, with two s, is encrypted. The server has to have a certificate for its name. If you signed it yourself, name the file with `redis.trust-certificates`.

Without encryption, a password is only sent to your own computer. If nobody else can listen in your network, `redis.allow-plaintext=true` allows it.

## If something goes wrong

If Redis does not answer in two seconds, or cannot be reached, the call throws a `RedisException`. The connection is opened again by itself. While it is away, calls fail at once instead of
waiting one after the other.

A command that may have arrived is never sent twice, so a counter does not count double. The exception tells you that nobody knows whether it was carried out.

With [`summer-monitor`](../live/health-and-metrics.md), `/health` asks Redis too.

## Limits

- A value has up to 1 MB (`redis.max-value`). Large ones hold up everybody else on the connection.
