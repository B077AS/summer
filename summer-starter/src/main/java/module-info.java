/** The pieces an application imports: the HTTP server and request logging. */
module io.github.b077as.summer.starter {
    requires transitive io.github.b077as.summer.core;
    requires transitive io.github.b077as.summer.http;
    requires transitive io.github.b077as.summer.web;
    requires org.slf4j;
    requires jul.to.slf4j;

    exports io.github.b077as.summer.starter;
}
