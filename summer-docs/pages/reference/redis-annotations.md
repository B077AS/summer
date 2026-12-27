---
title: Redis annotations
group: Reference
position: 935
description: The annotation of summer-redis, for an application that uses more than one Redis server.
---

These are in `summer-redis`. Switch it on with `@Use(Redis.class)`. The guide: [Redis](../data/redis.md).

## `@RedisServers`

Further Redis servers beside the main one.

**Goes on:** the application class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | texts | required | their names |

```java Shop.java
@App
@Use(Redis.class)
@RedisServers("cache")
public class Shop {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

`redis.cache.url` and the other [settings](settings.md#redis) set it up. A constructor parameter `Redis cache` or `Redis cacheRedis` is that one. In `cache.store`, `security.store` and
`events.store` the name means it too.

It does not compile if one of `@Databases` has the same name.
