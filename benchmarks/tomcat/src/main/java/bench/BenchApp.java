package bench;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.startup.Tomcat;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.List;

/** Tomcat alone, with one servlet and no framework. */
public class BenchApp extends HttpServlet {
    private static final long serialVersionUID = 1L;

    public record Message(String message) {
    }

    public record User(long id, String name) {
    }

    public record Item(String name, int count, List<String> tags) {
    }

    public record Greeting(long id, String message) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static HikariDataSource db;

    public static void main(String[] args) throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://127.0.0.1/postgres");
        config.setUsername("postgres");
        config.setPassword("bench");
        config.setMaximumPoolSize(10);
        db = new HikariDataSource(config);

        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir("/tmp/tomcat");
        Connector connector = new Connector();
        connector.setPort(8080);
        connector.setProperty("maxKeepAliveRequests", "-1");
        connector.setProperty("maxConnections", "20000");
        tomcat.setConnector(connector);
        var context = tomcat.addContext("", null);
        Tomcat.addServlet(context, "bench", new BenchApp());
        context.addServletMappingDecoded("/", "bench");
        tomcat.start();
        tomcat.getServer().await();
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getServletPath();
        if (path.equals("/")) {
            send(response, "text/plain", "Hello, World!".getBytes(StandardCharsets.UTF_8));
        } else if (path.equals("/json")) {
            json(response, new Message("Hello, World!"));
        } else if (path.startsWith("/users/")) {
            long id = Long.parseLong(path.substring("/users/".length()));
            json(response, new User(id, "user " + id));
        } else if (path.startsWith("/greetings/")) {
            Greeting greeting = greeting(Long.parseLong(path.substring("/greetings/".length())));
            if (greeting == null) {
                response.sendError(404);
            } else {
                json(response, greeting);
            }
        } else {
            response.sendError(404);
        }
    }

    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        json(response, JSON.readValue(request.getInputStream(), Item.class));
    }

    private static Greeting greeting(long id) throws IOException {
        try (var connection = db.getConnection();
             var query = connection.prepareStatement("select id, message from greetings where id = ?")) {
            query.setLong(1, id);
            try (var row = query.executeQuery()) {
                return row.next() ? new Greeting(row.getLong(1), row.getString(2)) : null;
            }
        } catch (SQLException e) {
            throw new IOException(e);
        }
    }

    private static void json(HttpServletResponse response, Object value) throws IOException {
        send(response, "application/json", JSON.writeValueAsBytes(value));
    }

    private static void send(HttpServletResponse response, String type, byte[] body) throws IOException {
        response.setContentType(type);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }
}
