module io.github.b077as.summer.sample {
    requires io.github.b077as.summer.starter;
    requires static lombok;
    requires org.slf4j;

    opens sample to io.github.b077as.json;   // json77 reads and writes the records
}
