package bench;

import io.github.b077as.summer.core.App;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.data.Database;
import io.github.b077as.summer.starter.ServerModule;

@App
@Use({
        ServerModule.class,
        Database.class
})
public class BenchApp {
    void main(String[] args) {
        Summer.run(args);
    }
}
