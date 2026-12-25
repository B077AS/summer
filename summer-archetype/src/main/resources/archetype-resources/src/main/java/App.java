package ${package};

import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;

@io.github.b077as.summer.core.App
@Use(Modules.class)
public class App {
    void main(String[] args) {
        Summer.run(args);
    }
}
