package sample;

import io.github.b077as.summer.core.App;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.data.Database;
import io.github.b077as.summer.openapi.OpenApi;
import io.github.b077as.summer.pages.Pages;
import io.github.b077as.summer.starter.ServerModule;

/**
 * A small notes service: {@code curl --json '{"text":"buy milk"}' localhost:8080/notes}, then {@code curl localhost:8080/notes}.
 * The API is described at {@code http://localhost:8080/docs}, and {@code http://localhost:8080/board} shows the notes as a page,
 * in English or Italian. {@code mvn compile exec:exec -Pdev} rebuilds and reloads that page whenever a file is saved.
 */
@App
@Use({ServerModule.class, OpenApi.class, Pages.class, Database.class})
public class NotesApp {
    public static void main(String[] args) throws InterruptedException {
        Summer.run(new NotesAppWiring(), args).await();
    }
}
