package io.github.b077as.summer.data;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(Database.class)}: a {@link Db} and, as a {@code DataSource}, its {@link Pool}. Properties: {@code db.url},
 * {@code db.user}, {@code db.password}, {@code db.pool.size} (10), {@code db.pool.wait} (5s),
 * {@code db.pool.lifetime} (30m), {@code db.query.timeout} (0s: none). {@code db.pools.<name>} is the size of a further pool of
 * the same database, for {@link Tx#pool} and {@link Db#on}. For more than one database, {@link Databases}.
 */
@Module
@Use({Pool.class, Db.class})
public class Database {
    private Database() { }
}
