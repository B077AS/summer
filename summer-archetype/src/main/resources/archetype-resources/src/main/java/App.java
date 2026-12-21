package ${package};

import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.starter.ServerModule;

@io.github.b077as.summer.core.App
@Use(ServerModule.class)
public class App {
    public static void main(String[] args) throws InterruptedException {
        Summer.run(new AppWiring(), args).await();
    }
}
