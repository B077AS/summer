---
title: Logging
group: Start
position: 50
description: "Write to the log, choose what is in it and where it goes, and use Log4j or another library in place of Logback."
---

The starter brings everything: [SLF4J](https://www.slf4j.org), which your code writes to, and [Logback](https://logback.qos.ch), which puts it on the console.

## Write to the log

Put `@Slf4j` on the class. It is from Lombok, and gives you `log`:

```java Cashier.java
@Slf4j
@Component
public class Cashier {

    public void pay(int number) {
        log.info("order {} is paid", number);
    }

    public void refund(int number) {
        try {
            sendMoneyBack(number);
        } catch (IllegalStateException e) {
            log.error("order {} could not be refunded", number, e);
        }
    }

    private void sendMoneyBack(int number) {
        throw new IllegalStateException("the bank is closed");
    }
}
```

Each `{}` is replaced by the next value. An exception comes last, without a `{}`, and is written with its stack trace.

There are five levels: `error`, `warn`, `info`, `debug` and `trace`. Without a file of your own, the log shows `info` and what is worse.

> [!WARNING]
> Never log passwords, tokens or card numbers. Logs are copied and read by many.

## Without Lombok

Write the line yourself that `@Slf4j` makes:

```java Baker.java
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Component
public class Baker {
    private static final Logger log = LoggerFactory.getLogger(Baker.class);

    public void bake() {
        log.info("the bread is ready");
    }
}
```

## `@Slf4j` or `@Log`

Lombok has `@Log` too. It uses the logger of the JDK, `java.util.logging`. Both work, and both end up in the same log:

| | `@Slf4j` | `@Log` |
|---|---|---|
| A value in the text | `log.info("order {} is paid", number)` | `log.info("order " + number + " is paid")` |
| An exception | `log.error("it failed", e)` | `log.log(Level.SEVERE, "it failed", e)` |
| Levels | `error`, `warn`, `info`, `debug`, `trace` | `severe`, `warning`, `info`, `fine`, `finer`, `finest` |
| For debugging | `log.debug(...)`, switched on in `logback.xml` | `log.fine(...)` is dropped by the JDK, whatever `logback.xml` says |

Take `@Slf4j` if you have no reason for the other.

What libraries write through `java.util.logging` or `System.Logger` arrives in the same log as well.

## Requests

One line for each request, if you want that:

```properties
summer.request-log=true
```

```text The log
10:30:45.588 INFO  summer.requests - GET /orders/7 200 8597us
```

What stands after the `?` of an address is left out, since it can be a secret.

## Choose what is logged, and where

Put a `logback.xml` into `src/main/resources`. It replaces the one from Summer completely. This one shows more from your own classes:

```xml logback.xml
<configuration>
    <conversionRule conversionWord="colors" class="io.github.b077as.summer.starter.log.LogColors"/>

    <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
        <encoder>
            <pattern>%d{HH:mm:ss.SSS} %colors(%-5level) %colors(%logger{36}){logger} - %msg%n</pattern>
        </encoder>
    </appender>

    <logger name="com.example" level="DEBUG"/>

    <root level="INFO">
        <appender-ref ref="CONSOLE"/>
    </root>
</configuration>
```

`%colors` gives the colors of Summer. Other colors are a [setting](../reference/settings.md#log).

To write to a file, a new one each day, and keep them for 30 days:

```xml logback.xml
<configuration>
    <appender name="FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
        <rollingPolicy class="ch.qos.logback.core.rolling.TimeBasedRollingPolicy">
            <fileNamePattern>logs/app-%d.log</fileNamePattern>
            <maxHistory>30</maxHistory>
        </rollingPolicy>
        <encoder>
            <pattern>%d %-5level %logger{36} - %msg%n</pattern>
        </encoder>
    </appender>

    <root level="INFO">
        <appender-ref ref="FILE"/>
    </root>
</configuration>
```

## Another library

Your code writes to SLF4J, so what is behind it can change and your code stays the same. Leave Logback out, and add the other one. For Log4j 2:

```xml pom.xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-starter</artifactId>
    <exclusions>
        <exclusion>
            <groupId>ch.qos.logback</groupId>
            <artifactId>logback-classic</artifactId>
        </exclusion>
    </exclusions>
</dependency>
<dependency>
    <groupId>org.apache.logging.log4j</groupId>
    <artifactId>log4j-core</artifactId>
    <version>2.26.1</version>
</dependency>
<dependency>
    <groupId>org.apache.logging.log4j</groupId>
    <artifactId>log4j-slf4j2-impl</artifactId>
    <version>2.26.1</version>
</dependency>
```

Delete your `logback.xml`, and write a `log4j2.xml` in its place:

```xml log4j2.xml
<Configuration>
    <Appenders>
        <Console name="console">
            <PatternLayout pattern="%d{HH:mm:ss.SSS} %-5level %logger{36} - %msg%n"/>
        </Console>
    </Appenders>
    <Loggers>
        <Logger name="com.example" level="debug"/>
        <Root level="info">
            <AppenderRef ref="console"/>
        </Root>
    </Loggers>
</Configuration>
```

Any library with a provider for SLF4J 2 works in the same way. For `slf4j-simple`, for example, that is one dependency and no file.

- Have only one of them. With two, SLF4J takes one and warns about it.
- The `log.colors` settings are for Logback only.
- For a native image, stay with Logback. The others are not tried there.
