package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Provide;
import io.github.b077as.summer.core.When;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Where sessions, refresh tokens, failed logins, known devices, rate limits, second factors and password resets are kept:
 * {@code security.store=memory}, the default, or {@code security.store=database}. In the database any instance can answer any
 * request, and a restart logs nobody out.
 * <p>
 * The database is the main one of {@code summer-data}, or the {@link DataSource} the application provides, a pooled one (of
 * several, the one named {@code dataSource}). Another one is meant by its name: {@code security.store=blog} with
 * {@code @Databases("blog")}, or with a {@code DataSource} component of that name. The {@code summer_*} tables are created when missing, unless
 * {@code security.jdbc.create-tables} is false. Tested on PostgreSQL 17, MySQL 8.4, MariaDB 11.4, SQLite and H2; another database
 * stops the start. SQLite is a file, so all instances have to be on one machine.
 * <p>
 * A component of the application that implements one of the interfaces, such as {@link SessionStore}, takes the place of that one.
 * Each part of the module brings the stores it needs: there is nothing here to call.
 */
public final class Stores {
    private static final String KEY = "security.store";

    private Stores() { }

    /**
     * The database to keep things in, or null for memory.
     *
     * @param all only so that they exist by now: which is which, the container knows
     */
    private static DataSource database(String store, Optional<DataSource> source, List<DataSource> all) {
        String name = store.strip();
        return switch (name) {
            case "memory" -> null;
            case "database" -> source.orElseThrow(() -> new ConfigException(List.of(KEY + "=database needs a database: add Database.class, "
                    + "from summer-data, to your @Use, or provide a DataSource (of several, one named dataSource)")));
            default -> Container.current(DataSource.class, name).or(() -> Container.current(DataSource.class, name + "Pool")).orElseThrow(() ->
                    new ConfigException(List.of(KEY + " is neither memory nor database, nor the name of one of your databases (@Databases)")));
        };
    }

    @Module
    public static final class OfSessions {
        private OfSessions() { }

        @Provide @When(missing = SessionStore.class)
        public static SessionStore sessionStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all,
                                                @Config("security.session.lifetime") @Default("12h") Duration lifetime,
                                                @Config("security.session.remember") @Default("30d") Duration remember,
                                                @Config("security.session.max-per-user") @Default("50") int perUser,
                                                @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            DataSource db = database(store, dataSource, all);
            return db == null ? new MemorySessionStore(perUser) : new JdbcSessionStore(db, lifetime, remember, perUser, create);
        }
    }

    @Module
    public static final class OfRefreshTokens {
        private OfRefreshTokens() { }

        @Provide @When(missing = RefreshStore.class)
        public static RefreshStore refreshStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all,
                                                @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            DataSource db = database(store, dataSource, all);
            return db == null ? new MemoryRefreshStore() : new JdbcRefreshStore(db, create);
        }
    }

    @Module
    public static final class OfLogins {
        private OfLogins() { }

        @Provide @When(missing = LoginAttempts.class)
        public static LoginAttempts loginAttempts(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all,
                                                  @Config("security.login.attempts") @Default("5") int perPair,
                                                  @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            DataSource db = database(store, dataSource, all);
            return db == null ? new MemoryLoginAttempts(perPair) : new JdbcLoginAttempts(db, perPair, create);
        }
    }

    @Module
    public static final class OfRates {
        private OfRates() { }

        @Provide @When(missing = RateLimiter.class)
        public static RateLimiter rateLimiter(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all,
                                              @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            DataSource db = database(store, dataSource, all);
            return db == null ? new MemoryRateLimiter() : new JdbcRateLimiter(db, create);
        }
    }

    @Module
    public static final class OfResets {
        private OfResets() { }

        @Provide @When(missing = ResetStore.class)
        public static ResetStore resetStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all,
                                            @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            DataSource db = database(store, dataSource, all);
            return db == null ? new MemoryResetStore() : new JdbcResetStore(db, create);
        }
    }

    /** Not in memory: a restart would lock out everybody who has a second factor, or let them in without it. */
    @Module
    public static final class OfSecondFactors {
        private OfSecondFactors() { }

        @Provide @When(missing = SecondFactorStore.class)
        public static SecondFactorStore secondFactorStore(@Config(KEY) @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all,
                                                          @Config("security.jdbc.create-tables") @Default("true") boolean create) {
            DataSource db = database(store, dataSource, all);
            if (db == null) throw new ConfigException(List.of("second factors have to outlive a restart: set " + KEY + "=database, or write a SecondFactorStore"));
            return new JdbcSecondFactorStore(db, create);
        }
    }
}
