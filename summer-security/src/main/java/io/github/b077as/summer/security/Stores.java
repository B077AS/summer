package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Provide;
import io.github.b077as.summer.core.RedisLink;
import io.github.b077as.summer.core.When;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Where sessions, refresh tokens, failed logins, known devices, rate limits, second factors and password resets are kept:
 * {@code security.store=memory}, the default, {@code security.store=database} or {@code security.store=redis}. In the last two any
 * instance can answer any request, and a restart logs nobody out.
 * <p>
 * The database is the main one of {@code summer-data}, or the {@link DataSource} the application provides, a pooled one (of
 * several, the one named {@code dataSource}). Another one is meant by its name: {@code security.store=blog} with
 * {@code @Databases("blog")}, or with a {@code DataSource} component of that name. The {@code summer_*} tables are created when missing, unless
 * {@code security.jdbc.create-tables} is false. Tested on PostgreSQL 17, MySQL 8.4, MariaDB 11.4, SQLite and H2; another database
 * stops the start. SQLite is a file, so all instances have to be on one machine.
 * <p>
 * Redis is that of {@code summer-redis}, or one of its {@code @RedisServers} by its name. Second factors stay in the database then:
 * they are to outlive whatever happens to Redis.
 * <p>
 * A component of the application that implements one of the interfaces, such as {@link SessionStore}, takes the place of that one.
 * Each part of the module brings the stores it needs: there is nothing here to call.
 */
public final class Stores {
    private static final String KEY = "security.store";

    private Stores() { }

    /** Where to keep things: in a database, in Redis, or, with neither, in memory. */
    private record Place(DataSource database, RedisLink redis) {
        <T> T choose(Supplier<T> memory, Function<DataSource, T> inDatabase, Function<RedisLink, T> inRedis) {
            return database != null ? inDatabase.apply(database) : redis != null ? inRedis.apply(redis) : memory.get();
        }
    }

    private static Place lasting(RedisLink redis) {
        redis.lasting(KEY);
        return new Place(null, redis);
    }

    /** @param all only so that they exist by now, as {@code servers}: which is which, the container knows */
    private static Place place(String store, Optional<DataSource> source, List<DataSource> all, List<RedisLink> servers) {
        String name = store.strip();
        switch (name) {
            case "memory" -> {
                return new Place(null, null);
            }
            case "database" -> {
                return new Place(source.orElseThrow(() -> new ConfigException(List.of(KEY + "=database needs a database: add Database.class, "
                        + "from summer-data, to your @Use, or provide a DataSource (of several, one named dataSource)"))), null);
            }
            case "redis" -> {
                return lasting(Container.current(RedisLink.class, "redis").orElseThrow(() ->
                        new ConfigException(List.of(KEY + "=redis needs Redis: add Redis.class, from summer-redis, to your @Use"))));
            }
            default -> {
                Optional<DataSource> database = Container.current(DataSource.class, name).or(() -> Container.current(DataSource.class, name + "Pool"));
                if (database.isPresent()) return new Place(database.get(), null);
                return lasting(Container.current(RedisLink.class, name + "Redis").orElseThrow(() -> new ConfigException(List.of(KEY
                        + " is neither memory nor database nor redis, nor the name of one of your databases (@Databases) or Redis servers (@RedisServers)"))));
            }
        }
    }

    @Module
    public static final class OfSessions {
        private OfSessions() { }

        @Provide @When(missing = SessionStore.class)
        public static SessionStore sessionStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all, List<RedisLink> servers,
                                                @Config("security.session.lifetime") @Default("12h") Duration lifetime,
                                                @Config("security.session.remember") @Default("30d") Duration remember,
                                                @Config("security.session.max-per-user") @Default("50") int perUser,
                                                @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            return place(store, dataSource, all, servers).choose(() -> new MemorySessionStore(perUser),
                    db -> new JdbcSessionStore(db, lifetime, remember, perUser, create), redis -> new RedisSessionStore(redis, lifetime, remember, perUser));
        }
    }

    @Module
    public static final class OfRefreshTokens {
        private OfRefreshTokens() { }

        @Provide @When(missing = RefreshStore.class)
        public static RefreshStore refreshStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all, List<RedisLink> servers,
                                                @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            return place(store, dataSource, all, servers).choose(MemoryRefreshStore::new, db -> new JdbcRefreshStore(db, create), RedisRefreshStore::new);
        }
    }

    @Module
    public static final class OfLogins {
        private OfLogins() { }

        @Provide @When(missing = LoginAttempts.class)
        public static LoginAttempts loginAttempts(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all, List<RedisLink> servers,
                                                  @Config("security.login.attempts") @Default("5") int perPair,
                                                  @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            return place(store, dataSource, all, servers).choose(() -> new MemoryLoginAttempts(perPair), db -> new JdbcLoginAttempts(db, perPair, create),
                    redis -> new RedisLoginAttempts(redis, perPair));
        }
    }

    @Module
    public static final class OfRates {
        private OfRates() { }

        @Provide @When(missing = RateLimiter.class)
        public static RateLimiter rateLimiter(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all, List<RedisLink> servers,
                                              @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            return place(store, dataSource, all, servers).choose(MemoryRateLimiter::new, db -> new JdbcRateLimiter(db, create), RedisRateLimiter::new);
        }
    }

    @Module
    public static final class OfResets {
        private OfResets() { }

        @Provide @When(missing = ResetStore.class)
        public static ResetStore resetStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all, List<RedisLink> servers,
                                            @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            return place(store, dataSource, all, servers).choose(MemoryResetStore::new, db -> new JdbcResetStore(db, create), RedisResetStore::new);
        }
    }

    /** Not in memory: a restart would lock out everybody who has a second factor, or let them in without it. */
    @Module
    public static final class OfSecondFactors {
        private OfSecondFactors() { }

        @Provide @When(missing = SecondFactorStore.class)
        public static SecondFactorStore secondFactorStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all, List<RedisLink> servers,
                                                          @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            return place(store, dataSource, all, servers).choose(() -> {
                throw new ConfigException(List.of("second factors have to outlive a restart: set " + KEY + "=database, or write a SecondFactorStore"));
            }, db -> new JdbcSecondFactorStore(db, create), redis -> new JdbcSecondFactorStore(dataSource.orElseThrow(() ->
                    new ConfigException(List.of("second factors have to outlive Redis: beside " + KEY + "=" + store.strip()
                            + ", add Database.class, from summer-data, to your @Use, or write a SecondFactorStore"))), create));
        }
    }
}
