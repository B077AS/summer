package ${package};

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Get;
import lombok.RequiredArgsConstructor;

@Controller("/hello")
@RequiredArgsConstructor
public class HelloController {
    @Config("app.greeting")
    private final String greeting;

    @Get("/{name}")
    String hello(String name) {
        return greeting + ", " + name + "!";
    }
}
