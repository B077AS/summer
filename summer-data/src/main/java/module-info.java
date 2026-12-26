@SuppressWarnings("requires-automatic")     // PostgreSQL's driver has no module-info of its own
/** A connection pool and SQL with mapped rows. */
module io.github.b077as.summer.data {
    requires static io.github.b077as.json;
    requires static org.postgresql.jdbc;        // only to listen to it
    requires transitive java.sql;
    requires transitive io.github.b077as.summer.core;

    exports io.github.b077as.summer.data;
}
