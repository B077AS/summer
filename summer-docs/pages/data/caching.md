---
title: Caching
group: Data
position: 340
description: Keep what a method returns, so that the next one who asks gets it at once.
---

Some answers take long to find and seldom change. Write `@Cached` on the method, and how long the answer is good for:

```java Product.java
public record Product(long id, String name, int cents) {
}
```

```java Catalog.java
@Component
@RequiredArgsConstructor
public class Catalog {
    private final Warehouse warehouse;

    @Cached("10m")
    public Product product(long id) {
        return warehouse.load(id);
    }

    @Forgets("product")
    public void rename(long id, String name) {
        warehouse.rename(id, name);
    }
}
```

```java Warehouse.java
@Component
public class Warehouse {
    private final Map<Long, Product> products = new ConcurrentHashMap<>();

    Product load(long id) {
        return products.get(id);
    }

    void rename(long id, String name) {
        products.computeIfPresent(id, (key, old) -> new Product(id, name, old.cents()));
    }
}
```

The first `product(7)` asks the warehouse. For the next ten minutes, `product(7)` returns the same object without asking. `product(8)` is another answer.

If a hundred people ask for the same product at the same moment, the method runs once, and all of them get what it returned.

## When something changes

`@Forgets("product")` on the method that changes it: afterwards, the next `product(7)` loads it again.

Summer looks for the arguments by their names. `rename(long id, ...)` has an `id`, so it forgets the product with that `id`. It looks inside the parameters too:

```java Stock.java
@Component
public class Stock {
    private final Map<Long, Product> products = new ConcurrentHashMap<>();

    @Cached("1h")
    public Product find(long id) {
        return products.get(id);
    }

    @Cached("5m")
    public List<Product> cheap(int below) {
        return products.values().stream().filter(p -> p.cents() < below).toList();
    }

    // the id is product.id()
    @Forgets("find")
    @Forgets(value = "cheap", all = true)
    public void save(Product product) {
        products.put(product.id(), product);
    }
}
```

A new price can change every list of cheap products. `all = true` forgets all of them, whatever the arguments were.

If Summer cannot tell what to forget, the build stops and says so. In a [transaction](transactions.md), it is forgotten once the transaction has ended, and before anything
that waits for the save, such as the listeners of its events. It is also forgotten if the changes are taken back: the next call then loads it again.

> [!NOTE]
> Both are for calls through the object, and for calls from one method to another in the same class. The class cannot be `final`, and the methods cannot be `private`.

## What to know

- **Return what nobody changes**, such as a record or `List.of(...)`. All callers get the same object.
- **The answer may depend on the parameters only.** Who is asking is not one of them: `Auth.user()` throws in a `@Cached` method, because the next caller would get the
  answer for somebody else. Pass the id of the user as a parameter.
- **Nothing is kept** of an exception, of `null` and of an empty `Optional`. The next call tries again.
- **Parameters** can be texts, numbers, enums, UUIDs, dates, and lists of these.
- **In a `@Tx` that can write**, the method always runs, so that you see your own changes. In a `@Tx(readOnly = true)` it takes what is kept, but keeps nothing new.
- **The class is a normal component**, of which there is one: a `@PerRequest` one cannot have `@Cached` methods.
- **It keeps 10,000 answers** for each method. Then the ones that nobody asked for go first. `@Cached(value = "10m", max = 500)` keeps fewer.

## Several servers

Each server keeps its own answers, in its memory. If one changes a product, the others still show the old one until its time is over.

With [Redis](redis.md) they share the answers, and a change counts everywhere:

```properties
cache.store=redis
redis.url=redis://localhost:6379
```

Nothing changes in your code. Each server also has a copy in its own memory, so most calls do not even ask Redis. When somebody forgets an answer, Redis tells all servers, usually within a
millisecond.

If Redis is away, nothing breaks: the methods run, as if they had no `@Cached`.

The answers are stored as JSON. If JSON cannot bring a type back as it was, the application says which one at the start. When you change a record, answers of the old shape are not used any more.

## In tests

A test sees kept answers too. To switch all of them off:

```properties
cache.enabled=false
```

## Is it worth it?

The [metrics](../live/health-and-metrics.md#metrics) `cache_hits_total` and `cache_loads_total` tell how often the method did not have to run.
