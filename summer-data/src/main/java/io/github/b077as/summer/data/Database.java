package io.github.b077as.summer.data;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(Database.class)}: a {@link Db} and, as a {@code DataSource}, its {@link Pool}. Properties: {@code db.url},
 * {@code db.user}, {@code db.password}, {@code db.pool.size} (10), {@code db.pool.wait} (5s),
 * {@code db.pool.lifetime} (30m), {@code db.query.timeout} (0s: none). For more than one, {@link Databases}.
 */
@Module
@Use({Pool.class, Db.class})
public class Database {
    private Database() { }
}
