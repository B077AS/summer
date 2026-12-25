package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Refresh tokens in a database that every instance shares. A rotation is one conditional update, so of two instances given
 * the same token only one can succeed.
 *
 * @see JdbcStores
 */
@Component
public class JdbcRefreshStore implements RefreshStore {
    private static final long PURGE_EVERY = 10 * 60_000L;

    private final Jdbc jdbc;
    private final AtomicLong purged = new AtomicLong();

    public JdbcRefreshStore(DataSource source, @Config("security.jdbc.create-tables") @Default("true") boolean create) {
        this.jdbc = new Jdbc(source);
        if (create) {
            jdbc.create("summer_refresh", "id VARCHAR(64) NOT NULL PRIMARY KEY, user_id VARCHAR(255) NOT NULL, "
                    + "hash VARCHAR(64) NOT NULL, expires BIGINT NOT NULL", "user_id");
        }
    }

    @Override public void create(String login, String userId, String hash, long expires) {
        jdbc.change(connection -> {
            Jdbc.update(connection, "INSERT INTO summer_refresh (id, user_id, hash, expires) VALUES (?, ?, ?, ?)",
                    login, userId, hash, expires);
            List<String> others = Jdbc.query(connection, "SELECT id FROM summer_refresh WHERE user_id = ? AND id <> ? ORDER BY expires DESC",
                    rows -> rows.getString(1), userId, login);
            for (int i = MemoryRefreshStore.PER_USER - 1; i < others.size(); i++) {
                Jdbc.update(connection, "DELETE FROM summer_refresh WHERE id = ?", others.get(i));
            }
            long now = System.currentTimeMillis();
            long last = purged.get();
            if (now - last > PURGE_EVERY && purged.compareAndSet(last, now)) {
                Jdbc.update(connection, "DELETE FROM summer_refresh WHERE expires <= ?", now);
            }
            return null;
        });
    }

    @Override public String rotate(String login, String hash, String next, long now) {
        return jdbc.with(connection -> Jdbc.update(connection,
                "UPDATE summer_refresh SET hash = ? WHERE id = ? AND hash = ? AND expires > ?", next, login, hash, now) != 1 ? null
                : Jdbc.query(connection, "SELECT user_id FROM summer_refresh WHERE id = ?", rows -> rows.getString(1), login)
                        .stream().findFirst().orElse(null));
    }

    @Override public String revoke(String login, long now) {
        return jdbc.with(connection -> {
            String userId = Jdbc.query(connection, "SELECT user_id FROM summer_refresh WHERE id = ? AND expires > ?",
                    rows -> rows.getString(1), login, now).stream().findFirst().orElse(null);
            // of two callers, only the one that removed it is told who it was
            return Jdbc.update(connection, "DELETE FROM summer_refresh WHERE id = ?", login) == 1 ? userId : null;
        });
    }

    @Override public void clear() {
        jdbc.change(connection -> Jdbc.update(connection, "DELETE FROM summer_refresh"));
    }

    @Override public void revokeAll(String userId) {
        jdbc.change(connection -> Jdbc.update(connection, "DELETE FROM summer_refresh WHERE user_id = ?", userId));
    }

    @Override public void revokeOthers(String userId, Set<String> logins) {
        jdbc.change(connection -> {
            for (String login : Jdbc.query(connection, "SELECT id FROM summer_refresh WHERE user_id = ?", rows -> rows.getString(1), userId)) {
                if (!logins.contains(login)) Jdbc.update(connection, "DELETE FROM summer_refresh WHERE id = ?", login);
            }
            return null;
        });
    }
}
