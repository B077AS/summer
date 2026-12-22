/** Sending e-mail. JDK only. */
module io.github.b077as.summer.mail {
    requires transitive io.github.b077as.summer.core;
    requires static transitive io.github.b077as.summer.scheduler;
    requires static transitive java.sql;

    exports io.github.b077as.summer.mail;
}
