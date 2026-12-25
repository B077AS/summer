@SuppressWarnings("requires-automatic")     // H2 has no module-info of its own
module io.github.b077as.summer.sample {
    requires io.github.b077as.summer.data;
    requires com.h2database;
    requires io.github.b077as.summer.starter;
    requires io.github.b077as.summer.openapi;
    requires io.github.b077as.summer.pages;
    requires static lombok;
    requires java.logging;     // Lombok's @Log; Summer sends it on to SLF4J

    exports sample to io.github.b077as.summer.core;   // Summer.run creates the class that the build generates there
    opens sample.model to io.github.b077as.json;   // json77 reads and writes the records
}
