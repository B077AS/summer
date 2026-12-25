package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

import javax.sql.DataSource;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Second factors in the application's database.
 *
 * @see JdbcStores
 */
@Component
public class JdbcSecondFactorStore implements SecondFactorStore {
    private final Jdbc jdbc;

    public JdbcSecondFactorStore(DataSource source, @Config("security.jdbc.create-tables") @Default("true") boolean create) {
        this.jdbc = new Jdbc(source);
        if (create) {
            jdbc.create("summer_factors", "user_id VARCHAR(255) NOT NULL PRIMARY KEY, secret VARCHAR(255) NOT NULL, "
                    + "confirmed INT NOT NULL, step BIGINT NOT NULL");
            jdbc.create("summer_recovery", "user_id VARCHAR(255) NOT NULL, code VARCHAR(64) NOT NULL, PRIMARY KEY (user_id, code)");
        }
    }

    @Override public Optional<Factor> get(String userId) {
        return jdbc.read(connection -> {
            List<Factor> found = Jdbc.query(connection, "SELECT secret, confirmed, step FROM summer_factors WHERE user_id = ?",
                    rows -> new Factor(rows.getString(1), rows.getInt(2) == 1, rows.getLong(3), Set.of()), userId);
            if (found.isEmpty()) return Optional.empty();
            Factor f = found.getFirst();
            Set<String> recovery = new HashSet<>(Jdbc.query(connection, "SELECT code FROM summer_recovery WHERE user_id = ?",
                    rows -> rows.getString(1), userId));
            return Optional.of(new Factor(f.secret(), f.confirmed(), f.step(), recovery));
        });
    }

    @Override public void put(String userId, Factor factor) {
        int confirmed = factor.confirmed() ? 1 : 0;
        jdbc.change(connection -> {
            Jdbc.update(connection, "DELETE FROM summer_recovery WHERE user_id = ?", userId);
            // changed in place, so that two at once do not both insert; the one that comes second to that changes it after all
            String change = "UPDATE summer_factors SET secret = ?, confirmed = ?, step = ? WHERE user_id = ?";
            if (Jdbc.update(connection, change, factor.secret(), confirmed, factor.step(), userId) == 0
                    && !Jdbc.insert(connection, "INSERT INTO summer_factors (user_id, secret, confirmed, step) VALUES (?, ?, ?, ?)",
                    userId, factor.secret(), confirmed, factor.step())) {
                Jdbc.update(connection, change, factor.secret(), confirmed, factor.step(), userId);
            }
            for (String code : factor.recovery()) {
                Jdbc.update(connection, "INSERT INTO summer_recovery (user_id, code) VALUES (?, ?)", userId, code);
            }
            return null;
        });
    }

    @Override public void remove(String userId) {
        jdbc.change(connection -> {
            Jdbc.update(connection, "DELETE FROM summer_recovery WHERE user_id = ?", userId);
            return Jdbc.update(connection, "DELETE FROM summer_factors WHERE user_id = ?", userId);
        });
    }

    @Override public boolean use(String userId, long step) {
        return jdbc.with(connection -> Jdbc.update(connection, "UPDATE summer_factors SET step = ? WHERE user_id = ? AND step < ?",
                step, userId, step) == 1);
    }

    @Override public boolean spend(String userId, String hash) {
        return jdbc.with(connection -> Jdbc.update(connection, "DELETE FROM summer_recovery WHERE user_id = ? AND code = ?",
                userId, hash) == 1);
    }
}
