package sample;

import io.github.b077as.summer.core.App;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.openapi.OpenApi;
import io.github.b077as.summer.starter.ServerModule;

/**
 * A small notes service: {@code curl --json '{"text":"buy milk"}' localhost:8080/notes}, then {@code curl localhost:8080/notes}.
 * The API is described at {@code http://localhost:8080/docs}.
 */
@App
@Use({ServerModule.class, OpenApi.class})
public class NotesApp {
    public static void main(String[] args) throws InterruptedException {
        Summer.run(new NotesAppWiring(), args).await();
    }
}
