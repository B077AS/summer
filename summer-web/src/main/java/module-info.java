/** Routing and JSON on top of the engine. Controllers are wired by summer-processor. */
module io.github.b077as.summer.web {
    requires transitive io.github.b077as.summer.http;
    requires transitive io.github.b077as.json;

    exports io.github.b077as.summer.web;
}
