---
title: Transactions
group: Data
position: 310
description: Keep several changes together so that all of them happen or none, and do something only after they are saved.
---

Money leaves one account and arrives at another. If something fails in between, neither should have happened. That is what `@Tx` is for:

```java Account.java
import io.github.b077as.summer.data.Version;

@Table("accounts")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Account {
    @Id
    private long id;
    private long cents;
    @Version
    private long version;
}
```

```java Accounts.java
public interface Accounts extends Repo<Account, Long> {
}
```

```java Bank.java
@Component
@RequiredArgsConstructor
public class Bank {
    private final Accounts accounts;

    @Tx
    public void move(long from, long to, long cents) {
        take(from, cents);
        Account target = accounts.find(to).orElseThrow(() -> new NotFound("no account " + to));
        target.setCents(target.getCents() + cents);
        accounts.save(target);
    }

    @Tx
    public void take(long id, long cents) {
        Account account = accounts.find(id).orElseThrow(() -> new NotFound("no account " + id));
        if (account.getCents() < cents) {
            throw new Conflict("not enough money");
        }
        account.setCents(account.getCents() - cents);
        accounts.save(account);
    }
}
```

When the method ends, everything is kept. When it ends with an exception, of any kind, everything is taken back.

- `move` calls `take`, which has `@Tx` too. Both are one transaction then. This also works for calls within one class, as here.
- If a part of it has failed, the whole is taken back, even if you catch the exception.
- Without `@Tx`, every `save` stands for itself.

## Options

| Write | Get |
|---|---|
| `@Tx(readOnly = true)` | a method that only reads. Changing something is refused |
| `@Tx(timeout = "10m")` | another time limit for each statement than `db.query.timeout` |
| `@Tx(pool = "reports")` | [connections of its own](databases.md#connections-for-one-kind-of-work) |

## In code

```java Import.java
@Component
@RequiredArgsConstructor
public class Import {
    private final Accounts accounts;

    public void run(List<Account> list) {
        Transaction.run(() -> {
            accounts.save(list);
            Transaction.afterCommit(() -> System.out.println("saved " + list.size()));
        });
    }
}
```

| Method | Does |
|---|---|
| `Transaction.run(...)` | what `@Tx` does |
| `Transaction.call(readOnly, ...)` | the same, and returns something |
| `Transaction.afterCommit(...)` | runs this when everything is saved, and not at all if it is taken back |
| `Transaction.separately(...)` | a transaction of its own, which stays even if the one around it is taken back |

## Mail and jobs

An e-mail cannot be taken back. So what goes out has to wait until the data is saved:

- **A [job](../jobs/jobs.md)** that you schedule in a `@Tx` belongs to it. If the transaction is taken back, the job never existed. This holds with `scheduler.store=database`.
- **Mail** through the [`Outbox`](../jobs/mail.md#never-lose-a-message) is the same.
- **Anything else** goes into `Transaction.afterCommit`.

## Two people change the same row

Ann and Ben open the same product. Both save, and Ben's change overwrites Ann's without anybody noticing. A field with `@Version` prevents this: the second `save` is a
`DataException.Conflict`. Read the row again, and decide.

> [!TIP]
> Keep transactions short. Do not call another service in one: the connection waits with you, and there are only ten.
