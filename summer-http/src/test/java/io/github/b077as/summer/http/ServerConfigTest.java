package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class ServerConfigTest {
    private static final int CPUS = Math.max(1, Runtime.getRuntime().availableProcessors());

    @Test void automaticLoopsFollowTheHandlerModel() {
        assertEquals(Math.max(1, CPUS / 4), ServerConfig.builder().build().loops, "virtual-thread handlers: few loops (see the benchmark notes)");
        assertEquals(CPUS, ServerConfig.builder().executor(Runnable::run).build().loops, "inline handlers run on the loops: one per CPU");
        assertEquals(3, ServerConfig.builder().loops(3).build().loops, "explicit wins");
    }

    @Test void everyTimeoutAndLimitIsFiniteByDefault() {
        ServerConfig c = ServerConfig.builder().build();
        assertTrue(c.headerTimeoutNanos > 0 && c.bodyTimeoutNanos > 0 && c.idleTimeoutNanos > 0 && c.writeTimeoutNanos > 0);
        assertTrue(c.maxRequestLine > 0 && c.maxHeaderBytes > 0 && c.maxHeaderCount > 0 && c.maxBodyBytes > 0 && c.maxConnections > 0 && c.maxPipeline > 0);
    }

    @Test void invalidValuesAreRejectedAndNoTimeoutIsNotAnOption() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().idleTimeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().headerTimeout(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().port(70000));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().maxRequestLine(1000).maxHeaderBytes(500).build());
    }
}
