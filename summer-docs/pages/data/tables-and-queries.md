---
title: Tables and queries
group: Data
position: 300
description: Turn classes into tables, save and read rows, write queries in SQL that the build and the start both check.
---

`summer-data` keeps your objects in PostgreSQL, MySQL, MariaDB, SQLite or H2. You write classes for the tables and plain SQL for the queries.

## Set it up

Add `summer-data` and the driver of your database to the `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-data</artifactId>
</dependency>
<dependency>
    <groupId>org.postgresql</groupId>
    <artifactId>postgresql</artifactId>
    <version>42.7.15</version>
</dependency>
```

Add `Database.class` to your modules, and say where the database is:

```properties
db.url=jdbc:postgresql://localhost/shop
db.user=shop
db.password=${SHOP_PASSWORD}
```

| Database | Address |
|---|---|
| PostgreSQL | `jdbc:postgresql://localhost/shop` |
| MySQL | `jdbc:mysql://localhost/shop` |
| MariaDB | `jdbc:mariadb://localhost/shop` |
| SQLite, one file | `jdbc:sqlite:shop.db` |
| H2, in memory, for tests | `jdbc:h2:mem:shop` |

While you develop, also write this into `application-dev.properties`. Then the tables are made for you ([more](changing-tables.md)):

```properties
db.schema=apply
```

## A table

```java Product.java
import io.github.b077as.summer.data.Length;

@Table("products")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Product {
    @Id
    private long id;

    @Length(max = 100)
    private String name;

    @Index
    private String category;

    private BigDecimal price;

    @Nullable
    private String color;

    @Created
    private Instant createdAt;
}
```

Each field is a column: `createdAt` is `created_at`. A record works as well as a class.

- **A column may not be empty,** unless you write `@Nullable` or use an `Optional`.
- **The id** is given by the database if it is a `long` or an `int`. A `UUID` is made for you. An id that you set yourself is kept.
- **A text** has at most 255 characters. `@Length(max = ...)` changes that, and `@Text` takes the limit away.

All annotations for columns are in [Data annotations](../reference/data-annotations.md).

## Save and read

Write an interface. The two types are the table and its id:

```java Products.java
public interface Products extends Repo<Product, Long> {

    @Query("select * from products where category = :category order by name")
    List<Product> inCategory(String category);

    @Query("select * from products where name = :name")
    Optional<Product> named(String name);

    @Query("update products set price = price * :factor where category = :category")
    int raise(String category, BigDecimal factor);
}
```

There is no class to write for it. Ask for it like for any component:

```java NewProduct.java
public record NewProduct(String name, String category, BigDecimal price, Optional<String> color) {
}
```

```java ShopController.java
@Controller("/products")
@RequiredArgsConstructor
public class ShopController {
    private final Products products;

    @Get
    List<Product> all(Optional<String> category) {
        return category.map(products::inCategory).orElseGet(products::all);
    }

    @Get("/{id}")
    Optional<Product> one(long id) {
        return products.find(id);
    }

    @Post
    Product add(NewProduct body) {
        Product product = new Product();
        product.setName(body.name());
        product.setCategory(body.category());
        product.setPrice(body.price());
        product.setColor(body.color().orElse(null));
        return products.save(product);
    }

    @Delete("/{id}")
    void remove(long id) {
        products.delete(id);
    }
}
```

`NewProduct` has only what a client may say. If the route took a `Product`, they could choose the id as well.

Every `Repo` has these from the start:

| Method | Does |
|---|---|
| `save(row)` | adds it, or changes the row with this id. Returns it with its id and times |
| `save(list)` | saves many quickly: all of them or none |
| `find(id)` | one row, or empty |
| `all()` | all rows |
| `all(page)` | [one page](#one-page-of-many) |
| `each(row -> ...)` | all rows one by one, however many there are |
| `delete(id)` | removes it. `false` if it was not there |
| `count()` | how many there are |

## Your own queries

`@Query` takes any SQL that your database understands. `:name` is the parameter with this name. It goes to the database apart from the SQL, so nobody can slip in SQL of
their own.

What the method returns says what you want:

| Return | Get |
|---|---|
| `List<Product>` | all rows |
| `Optional<Product>` | one row, or empty |
| `Page<Product>` | one page of them |
| `long`, `String`, an enum, ... | one value |
| `int` after an `update` or `delete` | how many rows were changed |
| `void` | nothing |
| a record with `@Row` | the columns you chose |

```java CategorySize.java
@Row
public record CategorySize(String category, long products) {
}
```

```java Statistics.java
public interface Statistics extends Repo<Product, Long> {

    @Query("select category, count(*) as products from products group by category")
    List<CategorySize> sizes();

    @Query("select * from products where id in (:ids)")
    List<Product> these(Collection<Long> ids);
}
```

Mistakes show early. A `:name` that is no parameter does not compile. And every query is tried when the application starts: if a table or a column does not exist, it does not start, and says which
method is wrong.

## Optional filters

A search often has filters that somebody may leave empty. Take each one as an `Optional`, and write its condition like this:

```java ProductSearch.java
public interface ProductSearch extends Repo<Product, Long> {

    @Query("""
            select * from products
            where (:category is null or category = :category)
              and (:color is null or color = :color)
              and (:cheapest is null or price >= :cheapest)
            order by name, id
            """)
    List<Product> search(Optional<String> category, Optional<String> color, Optional<BigDecimal> cheapest);
}
```

```java
List<Product> yellow = search.search(Optional.empty(), Optional.of("yellow"), Optional.empty());
```

An empty `Optional` is `null` in the database, so its condition is true for every row. A route can take the same `Optional` parameters and pass them on, and with a `PageRequest` the result
comes in [pages](#one-page-of-many).

On a large table, look at what your database does with such a query (`explain`): it may use an index less well than for a query with only the conditions in use. If the user also chooses the
order or the tables, put the SQL together yourself [with the `Db`](#without-a-repository).

## One page of many

```java Search.java
public interface Search extends Repo<Product, Long> {

    @Query("select * from products where name like :pattern order by name, id")
    Page<Product> named(String pattern, PageRequest page);
}
```

```java
Page<Product> second = search.named("Sun%", new PageRequest(2, 20));
```

| `Page` | Is |
|---|---|
| `items()` | the rows on this page |
| `number()`, `size()` | which page, from 1, and how large |
| `total()`, `pages()` | how many rows and pages there are |
| `hasPrevious()`, `hasNext()` | whether there is one before or after |

The query needs an `order by`; otherwise a row could be on two pages.

## Relations

A message belongs to a room, and a room has messages:

```java Room.java
@Table("rooms")
public record Room(@Id long id, String name, @Link("roomId") Many<Message> messages) {
}
```

```java Message.java
@Table("messages")
public record Message(
        @Id long id,
        long roomId,
        String body,
        @Link(value = "roomId", onDelete = OnDelete.CASCADE) One<Room> room) {
}
```

The column is `roomId`. The `One` and the `Many` are not columns, but the way to the other rows. They are only filled when a method asks for it with `@Load`:

```java Messages.java
public interface Messages extends Repo<Message, Long> {

    @Load("room")
    @Query("select * from messages order by id")
    List<Message> withRooms();
}
```

```java
String room = messages.withRooms().getFirst().room().get().name();
```

That is two queries, no matter how many messages there are. If you read a relation that was not loaded, you get an exception that tells you which `@Load` is missing. So a
query never hides behind a getter.

`onDelete` says what happens to the messages when the room is deleted: [`RESTRICT`, `CASCADE` or `SET_NULL`](../reference/data-annotations.md#link).

Two tables that both have many of each other need a table in between. Write a class for it, with two `@Id` fields.

## Without a repository

For SQL that you put together yourself, take the `Db`:

```java Cleaner.java
@Component
@RequiredArgsConstructor
public class Cleaner {
    private final Db db;

    public int clean(String category) {
        return db.sql("delete from products where category = :category")
                .bind("category", category)
                .update();
    }

    public Optional<CategorySize> size(String category) {
        return db.sql("select category, count(*) as products from products where category = :c group by category")
                .bind("c", category)
                .find(CategorySize.class);
    }
}
```

| Method | Gives |
|---|---|
| `list(Type.class)` | all rows |
| `find(Type.class)` | one, or empty |
| `one(Type.class)` | exactly one |
| `page(Type.class, page)` | one page |
| `each(Type.class, row -> ...)` | one after the other, for results that do not fit in memory |
| `update()` | how many rows were changed |

> [!WARNING]
> Always `bind` values. Never add what a user typed to the text of the SQL.

## When something goes wrong

| Exception | Means |
|---|---|
| `DataException.Duplicate` | there is already a row with this `@Unique` value or id |
| `DataException.BrokenLink` | it points to a row that is not there, or others still point to the one you delete |
| `DataException.Conflict` | somebody else has changed the row since you read it. Only with a `@Version` field |
| `DataException` | everything else, with the SQL |

A client gets a 500 for each of them, until a [`@Catch`](../web/errors.md#your-own-exceptions) method says what it means:

```java Problems.java
@Component
public class Problems {

    @Catch
    Conflict twice(DataException.Duplicate e) {
        return new Conflict("this exists already");
    }
}
```
