/** Who may call what. */
module io.github.b077as.summer.security {
    requires transitive io.github.b077as.summer.web;
    requires transitive io.github.b077as.summer.core;
    requires static transitive java.sql;
    requires static java.net.http;
    requires transitive io.github.b077as.json;

    exports io.github.b077as.summer.security;
}
