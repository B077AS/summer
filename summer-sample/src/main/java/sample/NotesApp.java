package sample;

import io.github.b077as.summer.core.App;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.starter.ServerModule;

/** A small notes service. Try {@code curl -d "buy milk" localhost:8080/notes} and {@code curl localhost:8080/notes}. */
@App
@Use(ServerModule.class)
public class NotesApp {
    public static void main(String[] args) throws InterruptedException {
        Summer.run(new NotesAppWiring(), args).await();
    }
}
