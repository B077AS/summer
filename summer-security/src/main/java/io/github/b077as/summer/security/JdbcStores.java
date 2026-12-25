package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * For more than one instance: {@code @Use(JdbcStores.class)} keeps sessions, refresh tokens, failed logins, known
 * devices, rate limits, second factors and password resets in your
 * database, so that any of them can answer any request and a restart logs nobody out. With {@code summer-data} there is
 * nothing else to write:
 *
 * <pre>{@code
 * @App @Use({ServerModule.class, Database.class, FormLogin.class, JdbcStores.class})
 * }</pre>
 *
 * Without it the application provides the {@link javax.sql.DataSource}, a pooled one. The {@code summer_*} tables are created
 * when missing, unless {@code security.jdbc.create-tables} is false. Tested on PostgreSQL 17, MySQL 8.4, MariaDB 11.4, SQLite
 * and H2; another database stops the start. SQLite is a file, so all instances have to be on one machine.
 */
@Module
@Use({JdbcSessionStore.class, JdbcLoginAttempts.class, JdbcRefreshStore.class, JdbcRateLimiter.class,
        JdbcSecondFactorStore.class, JdbcResetStore.class})
public class JdbcStores {
    private JdbcStores() { }
}
