---
title: Data annotations
group: Reference
position: 930
description: Every annotation for tables, columns, relations, queries and transactions, with each value and an example.
---

These are in `summer-data`. Switch it on with `@Use(Database.class)`. The guides: [Tables and queries](../data/tables-and-queries.md),
[Transactions](../data/transactions.md), [Changing tables](../data/changing-tables.md).

"A field" below means a field of a class, or a component of a record.

## `@Table`

A class or record that is a table. Its fields are the columns: `createdAt` is `created_at`.

**Goes on:** a class or record.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the name of the table. Without it, the class name: `OrderLine` is `order_line` |
| `db` | text | none | which of the further [`@Databases`](#databases) it is in. Without it, the main one |

## `@Id`

The key of the row. If it is not set when you save, a `long` or `int` gets its number from the database, and a `UUID` is made. Put it on several fields for a key of
several parts.

**Goes on:** a field. **Values:** none.

## `@Column`

Another name for the column, or the number of digits of a `BigDecimal`.

**Goes on:** a field.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the name of the column |
| `precision` | number | `19` | how many digits in all |
| `scale` | number | `4` | how many of them after the point |

## `@Length`

The longest text the column takes. The `@Length` of `summer-web` works as well.

**Goes on:** a `String` field.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `max` | number | required | how many characters. Without the annotation, 255 |

## `@Text`

Text of any length.

**Goes on:** a `String` field. **Values:** none.

## `@Nullable`

The column may be empty. Without it, it may not. `Optional<...>` as the type says the same.

**Goes on:** a field, or the type of a parameter. **Values:** none.

## `@Unique`

No two rows have the same value. Saving a second one is a `DataException.Duplicate`.

**Goes on:** a field. **Values:** none.

## `@Index`

An index, so that searching by this column is quick.

**Goes on:** a field, or the class for an index of several fields. It can be there several times.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | texts | none | the fields, when it is on the class |
| `unique` | boolean | `false` | no two rows have the same values in them |

## `@Created`

Set to the current time when the row is first saved.

**Goes on:** a date and time field. **Values:** none.

## `@Updated`

Set to the current time each time the row is saved.

**Goes on:** a date and time field. **Values:** none.

## `@Version`

Counts how often the row was saved. If somebody else saved it since you read it, your save fails with `DataException.Conflict`, and overwrites nothing.

**Goes on:** a `long` or `int` field. **Values:** none.

These together, in one table:

```java Product.java
import io.github.b077as.summer.data.Version;

@Table("products")
@Index(value = {"category", "name"}, unique = true)
public record Product(
        @Id long id,
        String name,
        @Index String category,
        @Unique @Column("sku") String number,
        @Column(precision = 10, scale = 2) java.math.BigDecimal price,
        @Text String description,
        @Nullable String color,
        @Default("0") int stock,
        @Created Instant createdAt,
        @Updated Instant updatedAt,
        @Version long version) {
}
```

## `@Was`

The old name of something you renamed. Without it, a new name is a new column, and the old one stays behind with the data.

**Goes on:** a table, a field, or a constant of an enum.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the name before |

```java Customer.java
@Table("customers")
public record Customer(@Id long id, @Was("mail") String email, Status status) {
}
```

```java Status.java
public enum Status {
    ACTIVE,
    @Was("LOCKED") BLOCKED
}
```

## `@As`

Keeps a type of your own in a column, by turning it into something the database knows.

**Goes on:** the type itself, a field, or a parameter of a `@Query` method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | class | required | the `ColumnType` that turns it into a column and back |

```java Money.java
@As(MoneyColumn.class)
public record Money(long cents) {
}
```

```java MoneyColumn.java
public class MoneyColumn implements ColumnType<Money, Long> {

    @Override
    public Long write(Money value) {
        return value.cents();
    }

    @Override
    public Money read(Long column) {
        return new Money(column);
    }
}
```

## `@Json`

Keeps an object as JSON in one column. That is `jsonb` on PostgreSQL, `json` on MySQL and MariaDB, and text on the others.

**Goes on:** the type itself, a field, or a parameter of a `@Query` method. **Values:** none.

```java Invoice.java
@Table("invoices")
public record Invoice(@Id long id, Money total, @Json List<String> tags) {
}
```

## `@Link`

A relation to another table. `One<T>`: this row points to one of the others. `Many<T>`: the others point here.

**Goes on:** a field of the type `One` or `Many`.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | texts | required | the fields with the key: in this class for `One`, in the other for `Many` |
| `onDelete` | `OnDelete` | `RESTRICT` | what happens here when the row it points to is deleted |

| `OnDelete` | When the other row is deleted |
|---|---|
| `RESTRICT` | that is refused, as long as this row points to it |
| `CASCADE` | this row is deleted too |
| `SET_NULL` | this row stays, and points to nothing |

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

## `@Load`

Fetches relations together with the rows, with one more query for each relation. What is not loaded cannot be read: there are no hidden queries.

**Goes on:** a method of a repository.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | texts | required | the relations. `room.owner` goes on from the first to the next |

## `@Query`

The SQL of a method in a repository. `:name` is the parameter of that name.

**Goes on:** a method of a repository.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the SQL. Any statement your database knows |

```java Messages.java
public interface Messages extends Repo<Message, Long> {

    @Load("room")
    @Query("select * from messages where room_id = :roomId order by id")
    List<Message> inRoom(long roomId);

    @Query("update messages set body = :body where id = :id")
    int edit(long id, String body);

    @Query("select room_id, count(*) as messages from messages group by room_id")
    List<RoomSize> sizes();
}
```

## `@Row`

A record that a query returns, but that is not a table. Each component takes the column of its name.

**Goes on:** a record. **Values:** none.

```java RoomSize.java
@Row
public record RoomSize(long roomId, long messages) {
}
```

## `@Tx`

Runs the method in a transaction: all of it is kept, or nothing. Any exception takes everything back.

**Goes on:** a method of a component. It also counts when the class calls it itself.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `readOnly` | boolean | `false` | refuse to change anything |
| `timeout` | duration | none | how long each statement may take, instead of `db.query.timeout`. `0s` is without a limit |
| `pool` | text | none | whose connections to use: the name of one of `db.pools.*` |

```java Rooms.java
@Component
@RequiredArgsConstructor
public class Rooms {
    private final Messages messages;

    @Tx
    public void copy(long from, long to) {
        for (Message message : messages.inRoom(from)) {
            messages.save(new Message(0, to, message.body(), null));
        }
    }

    @Tx(readOnly = true, timeout = "10m", pool = "reports")
    public List<RoomSize> report() {
        return messages.sizes();
    }
}
```

```properties
db.pools.reports=2
```

## `@Databases`

More databases beside the main one. Each has its own settings and its own connections.

**Goes on:** the application class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | texts | required | their names. `blog` is set up with `db.blog.url`, `db.blog.user` and so on |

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

```java Post.java
@Table(value = "posts", db = "blog")
public record Post(@Id long id, String title) {
}
```

> [!NOTE]
> A transaction writes to one database. There is no commit that covers two.
