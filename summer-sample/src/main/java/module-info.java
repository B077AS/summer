module io.github.b077as.summer.sample {
    requires io.github.b077as.summer.starter;
    requires io.github.b077as.summer.openapi;
    requires io.github.b077as.summer.pages;
    requires static lombok;
    requires org.slf4j;

    opens sample.model to io.github.b077as.json;   // json77 reads and writes the records
}
