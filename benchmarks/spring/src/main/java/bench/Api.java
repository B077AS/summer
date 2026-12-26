package bench;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
public class Api {
    public record Message(String message) {
    }

    public record User(long id, String name) {
    }

    public record Item(String name, int count, List<String> tags) {
    }

    public record Greeting(long id, String message) {
    }

    private final JdbcClient db;

    public Api(JdbcClient db) {
        this.db = db;
    }

    @GetMapping(value = "/", produces = "text/plain")
    public String text() {
        return "Hello, World!";
    }

    @GetMapping("/json")
    public Message json() {
        return new Message("Hello, World!");
    }

    @GetMapping("/users/{id}")
    public User user(@PathVariable long id) {
        return new User(id, "user " + id);
    }

    @PostMapping("/echo")
    public Item echo(@RequestBody Item item) {
        return item;
    }

    @GetMapping("/greetings/{id}")
    public Greeting greeting(@PathVariable long id) {
        return db.sql("select id, message from greetings where id = ?")
                .param(id)
                .query((row, n) -> new Greeting(row.getLong(1), row.getString(2)))
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
