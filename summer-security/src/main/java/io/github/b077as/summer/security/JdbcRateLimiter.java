package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link RateLimiter} counted in the database for all instances together, whose clocks have to agree. An accepted call is
 * one conditional update.
 *
 * @see JdbcStores
 */
@Component
public class JdbcRateLimiter implements RateLimiter {
    private static final long PURGE_EVERY = 10 * 60_000_000L;

    private final Jdbc jdbc;
    private final AtomicLong purged = new AtomicLong();

    public JdbcRateLimiter(DataSource source, @Config("security.jdbc.create-tables") @Default("true") boolean create) {
        this.jdbc = new Jdbc(source);
        if (create) {
            jdbc.create("summer_rates", "id VARCHAR(64) NOT NULL PRIMARY KEY, tat BIGINT NOT NULL");
        }
    }

    @Override public void check(String key, int max, Duration window) {
        long interval = RateLimiter.interval(max, window) / 1000;   // microseconds
        long burst = interval * max;
        String id = Secrets.sha256(key);
        long wait = jdbc.with(connection -> take(connection, id, interval, burst));
        if (wait > 0) throw new TooManyAttempts((wait + 999_999) / 1_000_000, "too many requests, try again later");
    }

    /** 0 when counted, else the microseconds until there is room. */
    private long take(Connection connection, String id, long interval, long burst) throws SQLException {
        long now = System.currentTimeMillis() * 1000;
        long last = purged.get();
        if (now - last > PURGE_EVERY && purged.compareAndSet(last, now)) {
            Jdbc.update(connection, "DELETE FROM summer_rates WHERE tat < ?", now);   // a full bucket is no row at all
        }
        long latest = now + burst - interval;
        for (int tries = 0; tries < 5; tries++) {
            if (Jdbc.update(connection, "UPDATE summer_rates SET tat = (CASE WHEN tat > ? THEN tat ELSE ? END) + ? WHERE id = ? AND tat <= ?",
                    now, now, interval, id, latest) == 1) {
                return 0;
            }
            List<Long> found = Jdbc.query(connection, "SELECT tat FROM summer_rates WHERE id = ?", rows -> rows.getLong(1), id);
            if (found.isEmpty()) {
                if (Jdbc.insert(connection, "INSERT INTO summer_rates (id, tat) VALUES (?, ?)", id, now + interval)) return 0;
            } else if (found.getFirst() > latest) {
                return found.getFirst() - latest;
            }
        }
        return 1_000_000;   // the row keeps changing under us: that many calls at once can wait
    }
}
