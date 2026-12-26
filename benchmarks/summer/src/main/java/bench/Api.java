package bench;

import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.NotFound;
import io.github.b077as.summer.web.Post;
import lombok.RequiredArgsConstructor;

import java.util.List;

@Controller
@RequiredArgsConstructor
public class Api {
    public record Message(String message) {
    }

    public record User(long id, String name) {
    }

    public record Item(String name, int count, List<String> tags) {
    }

    private final Greetings greetings;

    @Get
    public String text() {
        return "Hello, World!";
    }

    @Get("/json")
    public Message json() {
        return new Message("Hello, World!");
    }

    @Get("/users/{id}")
    public User user(long id) {
        return new User(id, "user " + id);
    }

    @Post("/echo")
    public Item echo(Item item) {
        return item;
    }

    @Get("/greetings/{id}")
    public Greeting greeting(long id) {
        return greetings.find(id).orElseThrow(() -> new NotFound("no greeting " + id));
    }
}
