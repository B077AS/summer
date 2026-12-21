package sample;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.http.Status;
import lombok.RequiredArgsConstructor;

import java.util.stream.Collectors;

/** Routing by hand: {@code @Controller} and {@code @Get} arrive with the web layer (M4). */
@Component
@RequiredArgsConstructor
public class NotesHandler implements Handler {
    private final Notes notes;

    @Override
    public void handle(Exchange exchange) {
        var request = exchange.request();
        var response = exchange.response();
        if (!request.rawPath().equals("/notes")) {
            response.status(Status.NOT_FOUND).text("not found");
        } else if (request.method() == Method.POST) {
            response.status(Status.CREATED).text("note " + notes.add(request.bodyText()).id());
        } else {
            response.text(notes.all().stream().map(n -> n.id() + ". " + n.text()).collect(Collectors.joining("\n")));
        }
    }
}
