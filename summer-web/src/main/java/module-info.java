/** Routing and JSON on top of the engine. Controllers are wired by summer-processor. */
module io.github.b077as.summer.web {
    requires transitive io.github.b077as.summer.http;
    requires transitive io.github.b077as.json;
    requires transitive io.github.b077as.summer.core;
    // optional: an application that uses a codec requires the library in its own module-info
    requires static tools.jackson.databind;
    requires static com.fasterxml.jackson.annotation;
    requires static com.google.gson;

    exports io.github.b077as.summer.web;
    exports io.github.b077as.summer.jackson;
    exports io.github.b077as.summer.gson;
    exports io.github.b077as.summer.stomp;
}
