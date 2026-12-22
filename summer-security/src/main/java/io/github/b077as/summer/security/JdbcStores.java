package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * For more than one instance: {@code @Use(JdbcStores.class)} keeps sessions, refresh tokens, failed logins, known
 * devices, rate limits, second factors and password resets in your
 * database. The application provides the {@link javax.sql.DataSource}, a pooled one:
 *
 * <pre>{@code
 * @Module class Database {
 *     @Provide DataSource dataSource(...) { ... }
 * }
 * }</pre>
 *
 * The {@code summer_*} tables are created when missing, unless {@code security.jdbc.create-tables} is false. Tested on
 * PostgreSQL and H2.
 */
@Module
@Use({JdbcSessionStore.class, JdbcLoginAttempts.class, JdbcRefreshStore.class, JdbcRateLimiter.class,
        JdbcSecondFactorStore.class, JdbcResetStore.class})
public class JdbcStores {
    private JdbcStores() { }
}
