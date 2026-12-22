/** Summer's scheduler. JDK only. */
module io.github.b077as.summer.scheduler {
    requires transitive io.github.b077as.summer.core;
    requires transitive io.github.b077as.json;
    requires static transitive java.sql;

    exports io.github.b077as.summer.scheduler;
}
