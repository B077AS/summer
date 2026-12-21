/** Gson as the JSON library of an application. */
module io.github.b077as.summer.gson {
    requires transitive io.github.b077as.summer.core;
    requires transitive io.github.b077as.summer.web;
    requires transitive com.google.gson;

    exports io.github.b077as.summer.gson;
}
