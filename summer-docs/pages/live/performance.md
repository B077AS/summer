---
title: How fast it is
group: Going live
position: 640
description: Summer compared with Spring Boot, Quarkus, Tomcat, Netty and Go, how it was measured, and what the numbers do not say.
---

The same small application was written six times and measured on the same computer. Each server had 2 CPUs and 1 GB of memory.

## Requests per second

More is better. 64 connections ask as fast as they get answers.

| | Text | JSON | JSON, id in the path | JSON in and out |
|---|--:|--:|--:|--:|
| **Summer** | **116,000** | **100,000** | **75,000** | **80,000** |
| Netty, by hand | 107,000 | 94,000 | 103,000 | 73,000 |
| Quarkus | 92,000 | 83,000 | 83,000 | 70,000 |
| Go | 66,000 | 58,000 | 54,000 | 45,000 |
| Tomcat, by hand | 45,000 | 44,000 | 41,000 | 35,000 |
| Spring Boot | 33,000 | 32,000 | 27,000 | 26,000 |

Summer is about as fast as a server written by hand on Netty, except with an id in the path, where Netty is clearly ahead. It answers about three times as many requests as Spring Boot.

## With a database

Each request reads one row from PostgreSQL.

| | Requests per second |
|---|--:|
| Quarkus | 23,000 |
| Go | 21,000 |
| **Summer** | **20,000** |
| Tomcat, by hand | 18,000 |
| Spring Boot | 15,000 |

Summer answers 1.4 times as many as Spring Boot, and Quarkus and Go are a little ahead.

## Over HTTPS

| | HTTP/1.1 | HTTP/2 |
|---|--:|--:|
| **Summer** | **69,000** | **333,000** |
| Quarkus | 60,000 | 146,000 |
| Go | 57,000 | 45,000 |
| Spring Boot | 28,000 | 21,000 |

With HTTP/2, each of the 64 connections had 10 requests under way.

One in a hundred answers of Summer took longer than 12 ms over HTTP/1.1 with HTTPS. With Go it was 4 ms, with Spring Boot 7 ms, with Quarkus 9 ms.

## Start and memory

Less is better.

| | Start to first answer | Memory after some load | With 10,000 open connections |
|---|--:|--:|--:|
| Go | 18 ms | 14 MB | 202 MB |
| **Summer** | **553 ms** | **73 MB** | **88 MB** |
| Netty, by hand | 558 ms | 92 MB | 134 MB |
| Tomcat, by hand | 1,086 ms | 115 MB | 283 MB |
| Quarkus | 1,152 ms | 132 MB | 173 MB |
| Spring Boot | 2,619 ms | 174 MB | 351 MB |

## What this means for you

These requests do nearly nothing, so they show what the framework itself costs. In your application, the database and your own code take most of the time. It will not be three times as fast
as with Spring Boot. It starts faster, needs less memory, and leaves more of the CPU to your code.

> [!NOTE]
> Rounds differed by 15% and more. Where two numbers are that close, neither is the winner.

## How it was measured

- On 26 December 2026, on a Ryzen 5 5600 with Windows 11, in Linux containers of Docker Desktop.
- Java 25 without any options. Spring Boot 4.2.1, Quarkus 4.0.2, Tomcat 11.0.30, Netty 4.2.22, Go 1.27.
- With `wrk` and `h2load`. Three rounds in which the servers took turns, and the median counts.
- Spring Boot ran with its thread pool, because virtual threads were slower in this test. Quarkus ran on its event loop, its fastest way.

The code, the script and all results are in the folder [`benchmarks`](https://github.com/B077AS/summer/tree/master/benchmarks). Run them yourself, and tell us if a framework can do better.
