---
title: Changing tables
group: Data
position: 320
description: Your classes change, and the tables follow. What Summer does by itself, what it asks you, and how to write it in SQL.
---

There are two ways the tables change, and you do not need another tool for either:

- **By itself.** When the application starts, Summer compares your classes with the tables and makes the difference.
- **[Your own SQL](#your-own-sql),** for what a comparison cannot know, such as how to turn one value into another. You put it in a file, and it runs once.

`db.schema` says what happens at the start:

| `db.schema` | If something is different |
|---|---|
| `check`, the default | nothing is changed. The SQL is written to `db/pending.sql`, and the application does not start |
| `apply` | the tables are changed, and your files run |
| `off` | Summer does not look, and no file runs |

Use `apply` while you develop. In production there are two good ways: `apply` as well, if you like it simple. Or `check`, if somebody should read the SQL first and run it.

## What works by itself

| You | Then |
|---|---|
| add a class, a field, an `@Index` or a `@Link` | it is added. A field that may not be empty needs `@Default`, if there are rows |
| [rename](#rename-something) a class, a field or a value of an enum | it is renamed, and the data stays, if you say what it was called |
| remove a field or a class | **the data stays.** It is only deleted with `db.schema-drop=true` |
| add a value to an enum | it is allowed |
| remove a value of an enum | it is removed, if no row has it. Else the application does not start |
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
- a removed enum value that rows still have
- other `@Id` fields

For these you write the change yourself, in a file. If a file that has not run yet names the table and the column, Summer believes that you have taken care of it.

## Your own SQL

Put a file into `src/main/resources/db/changes`:

```sql db/changes/0001-fill-color.sql
update products set color = 'none' where color is null;
```

That is all. At the next start it runs, and it never runs again. The file is part of the jar, so it arrives on the server with the application.

A file can hold several statements, separated by `;`. It can be any SQL that your database takes: rows, indexes, views, functions, triggers.

The files run in the order of their names, so begin them with a number: `0001-`, `0002-`. They run after new tables and columns are there, and before anything is removed. So you can
move data from an old column to a new one.

### A folder on the server instead

`db.changes` can name a folder on disk, for files that are not built with the application:

```properties
db.changes=/etc/shop/changes
```

A relative path is looked up in two places: the folder that the application is started from, and the resources. When the two hold different files, the application does not
start, so that none is left out without a word. Only your application's own files count: a library in the jar cannot bring SQL with it.

### Data that only old databases have

A new database, on a new computer or in a test, gets its tables from your classes as they are today. Your files run on it too, so that it has its views and its first rows.
A file that only corrects old data has nothing to do there, and would even fail if it reads a column that you have removed since. Say so in its first line:

```sql db/changes/0002-split-name.sql
-- only for existing data
update customers set first_name = name where first_name is null;
```

On a new database this file is skipped, and counted as done. "New" means that none of the tables of your classes is there.

### What has run

Summer writes each file into the table `summer_changes`: its name, and a checksum of its statements. With several databases, each has its own folder (`db/<name>/changes`, in the resources too) and its own table.

| You | Then |
|---|---|
| change a statement of a file that has run, or add one | the application does not start, and says which file. Put it back, and write a new file |
| change only comments, blank lines, indentation or line endings | nothing happens |
| rename a file that has run | it does not run again, and the log says so |
| delete a file that has run everywhere | nothing happens. Old files do not have to stay for ever |

While you develop, you may want a file to run once more. Delete its line in `summer_changes`.

### When a file fails

The application does not start, and the message names the file and the statement. Correct it and start again.

| Database | What is left of the failed start |
|---|---|
| PostgreSQL, SQLite | nothing. All of it is taken back, the changes to your tables too. An index that is built [while the application writes](#indexes-are-built-while-the-application-writes) is the exception |
| MySQL, MariaDB, H2 | a file that only changes rows is taken back whole. A change to the structure, such as `create table`, cannot be taken back, so Summer keeps count: the next start goes on with the statement that failed |

In the second case, correct the statement that failed, or those after it, and leave the ones that ran as they are.

### Triggers and procedures

A trigger or a procedure has semicolons of its own. Summer keeps what is between `begin` and `end` together, so you write it as your database wants it:

```sql db/changes/0003-changed-at.sql
create trigger orders_changed after update of total on orders
begin
    update orders set changed_at = current_timestamp where id = new.id;
end;
```

This one is for SQLite. MySQL asks for more rights to make triggers than an application usually has: see its manual.

### What does not work

On PostgreSQL the files run in a transaction, so `vacuum`, which refuses to be in one, cannot be in a file.

## Tables that are in use

While you deploy, the old application is often still working with the tables. Two things keep a change from stopping it.

### It does not wait long for a lock

A change to a table has to wait until the statements that use the table are done, and everything that comes after it waits behind the change. So Summer waits 2 seconds, steps back to let the
others through, and tries again with a pause in between. After 10 tries, about a minute, the start fails and says so. Mostly a transaction that was left open is in the way.

`db.schema-lock-timeout` sets how long one try waits. This is for PostgreSQL, MySQL and MariaDB.

### Indexes are built while the application writes

On PostgreSQL, a plain `create index` holds back every insert and update until the index is there. When you add `@Index` or `@Unique` to a table that has rows, Summer builds the index
`concurrently`, after the other changes are in. MySQL and MariaDB let the application write by themselves.

In a file of your own, write it yourself:

```sql db/changes/0004-orders-by-day.sql
create index concurrently if not exists orders_by_day on orders (day);
```

With `if not exists`, it does not matter if a start was stopped while the index was being built. `drop index concurrently if exists` and `reindex ... concurrently` work too.

PostgreSQL takes such a statement only outside a transaction. Summer commits what ran before it, runs it alone, and goes on. So for this start a failure no longer takes everything back: the next
start goes on where this one stopped. Give the index a name. When a build fails, PostgreSQL leaves an unusable index behind, and Summer drops it by that name.

The same holds for a new `@Unique` over values that repeat: the start fails, the other changes are in, and the index is built once the rows are corrected.

### What stays slow

A change that rewrites a big table, such as another type for a column, keeps it locked for as long as it works. And on PostgreSQL, what a start has locked stays locked until its
transaction ends, so a new column followed by a long `update` of the same table keeps that table busy. Correct many rows in pieces, in a [job](../jobs/jobs.md).

## Several servers

They can start at the same time: on PostgreSQL, MySQL and MariaDB one of them changes the tables, and the others wait.

> [!WARNING]
> On MySQL, MariaDB and H2, a change to the structure of a table cannot be taken back. Make a backup before large changes, on any database.
