/** Summer's container runtime. JDK only. */
module io.github.b077as.summer.core {
    requires static transitive java.sql;     // only for events.store=database

    exports io.github.b077as.summer.core;
}
