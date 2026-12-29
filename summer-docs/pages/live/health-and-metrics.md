---
title: Health and metrics
group: Going live
position: 625
description: Tell a load balancer whether the application is well, and show Prometheus how it is doing.
---

Add `summer-monitor` to your dependencies and `Monitor.class` to your modules:

```xml pom.xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-monitor</artifactId>
</dependency>
```

The application then has three more addresses:

| Address | Answers | Who may ask |
|---|---|---|
| `/health` | 200 and `{"status":"up"}`, or 503 and `{"status":"down"}` | everybody |
| `/health/live` | 200, as long as the application answers at all | everybody |
| `/metrics` | numbers for Prometheus | who has the [token](#metrics) |

`/health` is for the load balancer: while it is 503, the server gets no visitors. `/health/live` is for whatever restarts an application that hangs, such as
Kubernetes. A restart does not bring back a database, so this one does not ask the checks.

## Health checks

The database of `summer-data` and [Redis](../data/redis.md) are checked by themselves. For anything else that you cannot work without, write a component:

```java PaymentsCheck.java
@Component
public class PaymentsCheck implements HealthCheck {
    private final Http http;

    public PaymentsCheck(Http http) {
        this.http = http;
    }

    @Override
    public void check() throws Exception {
        http.get("https://payments.example.com/ping").send();
    }
}
```

If the method returns, all is well. If it throws, or takes longer than 5 seconds, `/health` says "down".

> [!NOTE]
> Strangers only see "up" or "down". Which check failed, and why, is in your log: once when it breaks, and once when it is well again.

Many may ask at the same time: the checks run once, and the answer is good for a second. Check only what you really need. If the server for your mails is away
for a while, that is no reason to send all visitors away.

## Metrics

Prometheus asks `/metrics` every few seconds and draws curves from the answers. The numbers tell a lot about your application, so the address is closed until
you set a token, at least 16 characters long:

```properties
metrics.token=${METRICS_TOKEN}
```

```text prometheus.yml
scrape_configs:
  - job_name: my-app
    authorization:
      credentials: the-same-token
    static_configs:
      - targets: ["example.com:443"]
    scheme: https
```

If nobody but you can reach the server, `metrics.open=true` does without the token.

What is there without a line of code:

| Metric | What |
|---|---|
| `http_server_request_duration_seconds` | requests by method, route and status: how many, and how long they took |
| `http_server_open_connections` | open connections |
| `http_server_rejected_total` | requests that were malformed or too large |
| `http_server_timeouts_total` | connections that were too slow and were cut off |
| `db_pool_in_use`, `db_pool_size`, `db_pool_waiting` | the connections to the database, and who waits for one |
| `db_pool_timeouts_total` | who waited in vain. Above 0, the pool is too small or a query too slow |
| `job_duration_seconds` | runs of your jobs: which one, whether it went well, how long it took |
| `cache_hits_total`, `cache_shared_hits_total`, `cache_loads_total` | calls of `@Cached` methods that were answered from memory, from Redis, and by running the method |
| `cache_size` | results in memory |
| `redis_seconds` | commands to Redis: how many, and how long they took |
| `redis_failures_total` | commands without an answer: Redis was away or too slow |
| `redis_primary_changes_total` | how often [Sentinel](../data/redis.md#sentinel) or a [Cluster](../data/redis.md#cluster) put another primary in place of one |
| `redis_connections_total`, `redis_waiting` | how often the connection was opened, and commands that wait for their answer now |
| `shared_events_sent_total`, `shared_events_received_total` | `@Shared` events for other servers, and from them |
| `shared_events_dropped_total` | events that did not reach the others, because the database or Redis did not answer or did not keep up |
| `shared_events_waiting` | events not written yet |
| `jobs_running` | jobs at work now |
| `health_check_up` | 1 or 0 for each check |
| `jvm_memory_used_bytes`, `jvm_gc_seconds_total`, `process_cpu_seconds_total` and a few more | memory, garbage collection, processor |

A route counts as it is written: `/orders/{id}` is one, not one for each order.

## Your own numbers

Take `Metrics` in the constructor:

```java CheckoutController.java
@Controller("/checkout")
public class CheckoutController {
    private final Metrics metrics;

    public CheckoutController(Metrics metrics) {
        this.metrics = metrics;
    }

    @Post
    String pay(String country) {
        metrics.counter("orders", "country", country.equals("de") ? "de" : "other").add();
        return metrics.timer("payment").time(() -> callTheBank());
    }

    private String callTheBank() {
        return "paid";
    }
}
```

| Method | For |
|---|---|
| `counter(name, labels...).add()` | how often something happened. Shown as `orders_total` |
| `timer(name, labels...).time(work)` | how often and how long. Shown as `payment_seconds` |
| `timer(name, labels...).record(duration)` | the same, if you measured it yourself |
| `gauge(name, value, labels...)` | a number that goes up and down, such as the length of a queue. Say it once, at the start |

A component that has such a number of its own can offer it by itself:

```java Waitlist.java
@Component
public class Waitlist implements Measured {
    private final Queue<String> names = new ConcurrentLinkedQueue<>();

    @Override
    public void measure(Metrics metrics) {
        metrics.gauge("waitlist_length", names::size);
    }
}
```

> [!WARNING]
> Each new value of a label is a new row that stays in memory. Use what has few values, such as a country or a kind. Never use a user, a number or anything that a
> visitor types. After 1000 rows of one name, the rest is counted together as `other`.
