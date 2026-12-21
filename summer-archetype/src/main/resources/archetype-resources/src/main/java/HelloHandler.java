package ${package};

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.http.Exchange;
import io.github.b077as.summer.http.Handler;
import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class HelloHandler implements Handler {
    @Config("app.greeting")
    private final String greeting;

    @Override
    public void handle(Exchange exchange) {
        exchange.response().text(greeting + ", World!");
    }
}
