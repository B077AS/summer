package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.time.Duration;

/**
 * {@link RateLimiter} counted in the database for all instances together.
 *
 * @see JdbcStores
 */
@Component
public class JdbcRateLimiter implements RateLimiter {
    private final Jdbc jdbc;

    public JdbcRateLimiter(DataSource source, @Config("security.jdbc.create-tables") @Default("true") boolean create) {
        this.jdbc = new Jdbc(source);
        if (create) {
            jdbc.create("summer_limits", "id VARCHAR(64) NOT NULL PRIMARY KEY, since BIGINT NOT NULL, attempts INT NOT NULL");
        }
    }

    @Override public void check(String key, int max, Duration window) {
        if (max < 1 || window.toMillis() < 1) throw new IllegalArgumentException("a limit is at least 1 in a positive time");
        long wait = jdbc.with(connection -> JdbcLoginAttempts.count(connection, "summer_limits", Secrets.sha256(key), max,
                System.currentTimeMillis(), window.toMillis()));
        if (wait > 0) throw new TooManyAttempts((wait + 999) / 1000, "too many requests, try again later");
    }
}
