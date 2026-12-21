/** Jackson as the JSON library of an application. */
module io.github.b077as.summer.jackson {
    requires transitive io.github.b077as.summer.core;
    requires transitive io.github.b077as.summer.web;
    requires transitive tools.jackson.databind;

    exports io.github.b077as.summer.jackson;
}
