package bench;

import io.smallrye.common.annotation.Blocking;
import io.smallrye.common.annotation.NonBlocking;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;

/** What does not block runs on the event loop, the fastest way Quarkus has. The query runs on a worker thread. */
@Path("/")
@NonBlocking
public class Api {
    public record Message(String message) {
    }

    public record User(long id, String name) {
    }

    public record Item(String name, int count, List<String> tags) {
    }

    public record Greeting(long id, String message) {
    }

    private final DataSource db;

    public Api(DataSource db) {
        this.db = db;
    }

    @GET
    @Produces(MediaType.TEXT_PLAIN)
    public String text() {
        return "Hello, World!";
    }

    @GET
    @Path("/json")
    public Message json() {
        return new Message("Hello, World!");
    }

    @GET
    @Path("/users/{id}")
    public User user(long id) {
        return new User(id, "user " + id);
    }

    @POST
    @Path("/echo")
    public Item echo(Item item) {
        return item;
    }

    @GET
    @Path("/greetings/{id}")
    @Blocking
    public Greeting greeting(long id) throws SQLException {
        try (var connection = db.getConnection();
             var query = connection.prepareStatement("select id, message from greetings where id = ?")) {
            query.setLong(1, id);
            try (var row = query.executeQuery()) {
                if (!row.next()) {
                    throw new NotFoundException();
                }
                return new Greeting(row.getLong(1), row.getString(2));
            }
        }
    }
}
