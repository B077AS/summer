/** Testing an application: a JUnit extension and a client. */
module io.github.b077as.summer.test {
    requires transitive io.github.b077as.summer.core;
    requires transitive io.github.b077as.summer.http;
    requires transitive io.github.b077as.json;
    requires io.github.b077as.summer.starter;
    requires static io.github.b077as.summer.security;
    requires transitive org.junit.jupiter.api;
    requires java.net.http;

    exports io.github.b077as.summer.test;
}
