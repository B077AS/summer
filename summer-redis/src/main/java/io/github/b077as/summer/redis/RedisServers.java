package io.github.b077as.summer.redis;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Further Redis servers, on the application beside {@code @Use(Redis.class)}. {@code @RedisServers("cache")} makes a second
 * {@link Redis}, set up by {@code redis.cache.url} and so on as {@code redis.*} sets up the first. A parameter named {@code cache} or
 * {@code cacheRedis} is that one. In a setting such as {@code cache.store} its name means it too.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.CLASS)
@Documented
public @interface RedisServers {
    String[] value();
}
