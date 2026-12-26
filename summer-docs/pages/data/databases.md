---
title: Connections and several databases
group: Data
position: 330
description: How many connections you need, how to keep slow work away from fast work, and how to use a second database.
---

## Connections

The application keeps up to 10 connections open and lends them out, one for each query or transaction.

```properties
db.pool.size=20
db.pool.wait=5s
```

If all are in use, the next one waits. After `db.pool.wait` it gives up with an exception. That usually means that something holds its connection for too long, and seldom that there are too few.

All your servers together must not need more than the database allows. For PostgreSQL that is 100, if you have not changed it.

## A limit for slow queries

There is none by itself. One line sets it:

```properties
db.query.timeout=30s
```

A statement that takes longer is stopped. A method that is allowed more says `@Tx(timeout = "10m")`.

## Connections for one kind of work

A report runs for minutes, and ten of them take all connections. Then nobody can log in. Give the reports their own:

```properties
db.pool.size=10
db.pools.reports=2
```

```java Reports.java
@Component
@RequiredArgsConstructor
public class Reports {
    private final Db db;

    @Tx(readOnly = true, pool = "reports", timeout = "10m")
    public long yearly() {
        return db.sql("select count(*) from information_schema.tables").one(Long.class);
    }
}
```

It is the same database. Two reports run, the third waits, and everybody else goes on.

In code it is `db.on("reports", () -> ...)`. For jobs there is a setting: `scheduler.pool=jobs`.

## A second database

Name it on the application class:

```java Shop.java
@App
@Use(Database.class)
@Databases("blog")
public class Shop {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

```properties
db.url=jdbc:postgresql://localhost/shop
db.blog.url=jdbc:mariadb://localhost/blog
db.blog.user=blog
```

Every `db.*` setting exists for it too, with its name in the middle. A table says where it is:

```java Post.java
@Table(value = "posts", db = "blog")
public record Post(@Id long id, String title) {
}
```

```java Posts.java
public interface Posts extends Repo<Post, Long> {
}
```

The repository follows its table. For your own SQL, the name of the parameter decides: `Db blog` is that one, and `Db db` the main one.

> [!NOTE]
> One transaction writes to one database. A relation cannot lead from one to the other either.

## What to know about each

| Database | To know |
|---|---|
| PostgreSQL | the one with the fewest limits |
| MySQL, MariaDB | changes to tables cannot be taken back |
| SQLite | a file, for one computer. Only one can write at a time. Add `?journal_mode=WAL` to the address, and reading goes on meanwhile |
| H2 | good for tests |

They were tested with PostgreSQL 17, MySQL 8.4, MariaDB 11.4, SQLite 3.50 and H2 2.3. Any other database is refused at the start.
