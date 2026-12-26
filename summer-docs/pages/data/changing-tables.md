---
title: Changing tables
group: Data
position: 320
description: Your classes change, and the tables follow. What Summer does by itself, what it asks you, and how to write it in SQL.
---

When the application starts, Summer compares your classes with the tables. `db.schema` says what happens then:

| `db.schema` | If something is different |
|---|---|
| `check`, the default | nothing is changed. The SQL is written to `db/pending.sql`, and the application does not start |
| `apply` | the tables are changed |
| `off` | Summer does not look |

Use `apply` while you develop. In production there are two good ways: `apply` as well, if you like it simple. Or `check`, if somebody should read the SQL first and run it.

## What works by itself

| You | Then |
|---|---|
| add a class, a field, an `@Index` or a `@Link` | it is added. A field that may not be empty needs `@Default`, if there are rows |
| add a value to an enum | it is allowed |
| remove a field or a class | **the data stays.** It is only deleted with `db.schema-drop=true` |
| make a field longer or larger | it is changed |

```java Product.java
@Table("products")
public record Product(@Id long id, String name, @Default("0") int stock) {
}
```

If `stock` is new, all products that are there already get `0`.

## Rename something

A new name looks like a new column, and the data would stay behind in the old one. Say what it was called:

```java Customer.java
@Table("customers")
public record Customer(@Id long id, @Was("mail") String email) {
}
```

`@Was` works on fields, on classes and on the values of an enum. When it has run everywhere, you can remove it.

## What Summer refuses

It never guesses when data could be lost. These stop the start, with a message:

- a type that becomes smaller, or a different one
- a field that may no longer be empty, while there are empty ones
- `@Unique` on a column that has the same value twice
- other `@Id` fields

For these you write a change yourself.

## Your own SQL

Put a file into the folder `db/changes`, next to the application:

```sql db/changes/0001-fill-color.sql
update products set color = 'none' where color is null;
```

Each file runs once, in the order of the names. It runs after new columns are there and before anything is removed. So you can move data from an old column to a new one.

If a file names the table and the column that Summer has refused to change, it believes that you have taken care of it.

## Several servers

They can start at the same time: on PostgreSQL one of them changes the tables, and the others wait.

> [!WARNING]
> On MySQL, MariaDB and H2, a change to a table cannot be taken back. If a change fails halfway, repair the cause and start again: Summer goes on from there. Make a backup before
> large changes, on any database.
