package sample;

import io.github.b077as.summer.core.App;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.starter.ServerModule;

/** A small notes service: {@code curl --json '{"text":"buy milk"}' localhost:8080/notes}, then {@code curl localhost:8080/notes}. */
@App
@Use(ServerModule.class)
public class NotesApp {
    public static void main(String[] args) throws InterruptedException {
        Summer.run(new NotesAppWiring(), args).await();
    }
}
