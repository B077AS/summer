package ${package};

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AppTest {
    @Test
    void theServerStarts() {
        try (Container app = Summer.builder(App.class).args("--server.port=0").start()) {
            assertTrue(app.get(WebServer.class).port().isPresent());
        }
    }
}
