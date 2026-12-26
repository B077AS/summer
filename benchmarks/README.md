# Benchmarks

The same small application, written for Summer, Spring Boot, Quarkus, Tomcat, Netty and Go, and a script that compares them.

![Summer compared with Spring Boot, Quarkus, Tomcat, Netty and Go](../.github/benchmarks.svg)

All numbers are in [`results/2026-12-26/summary.md`](results/2026-12-26/summary.md), and what the tools printed is beside it.

## What is measured

| Test | Request |
|---|---|
| text | `GET /` answers `Hello, World!` |
| json | `GET /json` answers one small object, with 64 and with 512 connections |
| path | `GET /users/{id}`, another number each time |
| echo | `POST /echo` reads an object from JSON and sends it back |
| database | `GET /greetings/{id}` reads one of 10,000 rows from PostgreSQL 17 by its key, with 10 connections to the database |
| https | `GET /json` over TLS 1.3 and HTTP/1.1 |
| h2 | `GET /json` over TLS 1.3 and HTTP/2: 64 connections with 10 requests at a time |
| start | from starting the process to its first answer, median of 5 |
| connections | memory with 10,000 open connections that do nothing |

## How

- One computer: Ryzen 5 5600, Windows 11, Docker Desktop 28.5 (WSL 2). Everything runs in Linux containers that share one network.
- A server has **2 CPUs (two physical cores) and 1 GB**. The load runs on 4 other CPUs, the database on 4 more.
- Java runs **without any option**: Temurin 25.0.5 sees the 2 CPUs and 1 GB, and takes the serial collector and a heap of 256 MB for all alike.
- `wrk` 4.1 for HTTP/1.1, `h2load` 1.64 for HTTP/2. Each asks again as soon as it has an answer, so the server is always as busy as it can be. The times of
  the answers are those of a full server, not of a quiet one.
- Each test warms up for 6 seconds and is measured for 6. There are three rounds in which the servers take turns, and the median counts.
- CPU time is what the container used, divided by the requests.

| | Version | Set up |
|---|---|---|
| Summer | 0.1.0-SNAPSHOT | as its documentation says |
| Spring Boot | 4.2.1, Tomcat | with its thread pool, which is the default: virtual threads were slower here. `JdbcClient` for the query |
| Quarkus | 4.0.2 | on the event loop, its fastest way, and a worker thread for the query |
| Tomcat | 11.0.30 | one servlet, Jackson 3.3, HikariCP |
| Netty | 4.2.22 | by hand, on the event loop, Jackson 3.3. No database: a query would block the loop |
| Go | 1.27 | `net/http`, `encoding/json`, pgx 5.14 |

Tomcat closes a connection after 100 requests unless it is told otherwise. It was told otherwise.

## Before you believe them

- **Rounds differ by 15% and more**, because it is a desktop computer with other programs open. The table shows the lowest and the highest. Where they overlap, there is
  no winner: that is so for Summer and Netty in the text, json and echo tests.
- These requests do nearly nothing. In an application, most of the time goes to the database and to your own code, and there the difference is smaller. The
  database test shows it.
- **Quarkus is faster than Summer in the database test, and Go probably is too.** In the path test Netty is clearly faster. In the database test Summer uses less CPU for each request than any other, and does not use up its 2 CPUs.
- **Over HTTPS, the slowest answers of Summer (p99) take longer than those of Go and Spring Boot,** although it answers more requests.
- Go starts in no time and needs the least memory, as a native program does. Summer can be built as one too; here it ran on the JVM, as the other Java servers did.
- `wrk` sometimes counts "timeouts", for every server. They are none: the clock of Docker's Linux is set back by a millisecond or two every 30 seconds, and `wrk` takes
  a request that ends before it began for an endless one. No answer had an error status.
- Somebody who knows a framework better may make it faster. Tell us how.

## Run it yourself

You need Docker, a computer with 12 CPU threads, JDK 25 and Maven. On Windows, use Git Bash.

```sh
mvn install -DskipTests                      # Summer itself, in the folder above
cd benchmarks
for app in summer spring quarkus tomcat netty; do (cd $app && mvn package); done
docker run --rm -v "$PWD/go:/src" -w /src -e CGO_ENABLED=0 golang:1 go build -trimpath -o bench-go .
bash run.sh                                  # about 45 minutes, into results/<now>
node load/summary.js results/<now>
```

`SERVER_CPUS`, `LOAD_CPUS` and `DB_CPUS` choose the CPUs. Give the server whole cores: `lscpu -e` shows which threads share one.
