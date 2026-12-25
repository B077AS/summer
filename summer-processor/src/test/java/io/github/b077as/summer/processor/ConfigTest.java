package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Container;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Typed configuration: layering, binding and error reporting. */
class ConfigTest {
    @TempDir Path dir;

    private Compile compile() throws Exception {
        return new Compile(dir).sources("t",
                "@App public class Main { }",
                "public enum Mode { FAST, VERY_SAFE }",
                "public record Peer(String host, @Default(\"80\") int port) { }",
                "public record Limit(int count, @Default(\"1m\") Duration window) {"
                        + " public Limit { if (count < 0) throw new IllegalArgumentException(\"count must not be negative\"); } }",
                "@Config(\"app\") public record Settings1(String name, int maxSize, @Default(\"fast\") Mode mode, Optional<String> motto,"
                        + " List<String> hosts, Map<String, Integer> weights, Limit limit, Optional<Peer> peer, List<Peer> peers,"
                        + " Map<String, Peer> named) { }",
                "@Config(\"old\") public class Mutable { private int size = 7; private String label = \"unset\";"
                        + " public void setSize(int v) { size = v; } public void setLabel(String v) { label = v; }"
                        + " public String show() { return size + \" \" + label; } }",
                "@Component public class Report implements java.util.function.Supplier<String> { final String s;"
                        + " public Report(Settings1 a, Mutable m, @Config(\"app.name\") String name,"
                        + " @Config(\"app.retries\") @Default(\"3\") int retries, @Config(\"app.secret\") Optional<String> secret) {"
                        + " s = a.toString() + \" / \" + m.show() + \" / \" + name + \" \" + retries + \" \" + secret.orElse(\"-\"); }"
                        + " public String get() { return s; } }").expectSuccess();
    }

    private String report(Compile c, io.github.b077as.summer.core.Summer.Builder b) throws Exception {
        try (Container app = b.start()) {
            return (String) c.value(app, "t.Report");
        }
    }

    @Test void bindsEveryShapeFromProperties() throws Exception {
        Compile c = compile();
        c.resource("application.properties", """
                app.name=shop
                app.max-size=10
                app.mode=very-safe
                app.hosts=a, b
                app.weights.alpha=1
                app.weights.Beta=2
                app.limit.count=5
                app.limit.window=30s
                app.peers[0].host=p0
                app.peers[1].host=p1
                app.peers[1].port=81
                app.named.main.host=m
                old.size=9
                """);
        assertEquals("Settings1[name=shop, maxSize=10, mode=VERY_SAFE, motto=Optional.empty, hosts=[a, b], weights={Beta=2, alpha=1},"
                        + " limit=Limit[count=5, window=PT30S], peer=Optional.empty, peers=[Peer[host=p0, port=80], Peer[host=p1, port=81]],"
                        + " named={main=Peer[host=m, port=80]}] / 9 unset / shop 3 -",
                report(c, c.app("t.MainWiring")));
    }

    @Test void laterLayersWinAndPlaceholdersResolve() throws Exception {
        Compile c = compile();
        c.resource("application.properties", """
                base=sh
                app.name=${base}op
                app.max-size=1
                app.limit.count=1
                app.motto=${MOTTO_FROM_ENV:quiet}
                summer.config.import=optional:file:missing.properties,classpath:extra.properties
                """);
        c.resource("extra.properties", "app.limit.count=2\napp.hosts=imported\n");
        c.resource("application-prod.properties", "app.max-size=2\napp.secret=from-profile\n");
        Path external = dir.resolve("run");
        Files.createDirectories(external.resolve("config"));
        Files.writeString(external.resolve("config/application.properties"), "app.limit.window=2h\n");

        var builder = c.app("t.MainWiring").directory(external)
                .environment(Map.of("SUMMER_PROFILES", "prod", "APP_MAXSIZE", "4", "MOTTO_FROM_ENV", "loud ${not.expanded}", "APP_PEER_HOST", "e"))
                .args("--app.retries=9");
        String out = report(c, builder);
        assertTrue(out.contains("name=shop, maxSize=4"), out);
        assertTrue(out.contains("motto=Optional[loud ${not.expanded}]"), out);
        assertTrue(out.contains("hosts=[imported]"), out);
        assertTrue(out.contains("limit=Limit[count=2, window=PT2H]"), out);
        assertTrue(out.contains("peer=Optional[Peer[host=e, port=80]]"), out);
        assertTrue(out.endsWith("shop 9 from-profile"), out);
    }

    @Test void aDefaultOnTheFieldOfAClassWithSettersCounts() throws Exception {
        Compile c = new Compile(dir).sources("t", "@App public class Main { }",
                "@Config(\"x\") public class Cfg { @Default(\"5\") private int size; private int plain = 7; public void setSize(int s) { size = s; }"
                        + " public void setPlain(int p) { plain = p; } public String show() { return size + \" \" + plain; } }",
                "@Component public class Report implements java.util.function.Supplier<String> { final Cfg c; public Report(Cfg c) { this.c = c; }"
                        + " public String get() { return c.show(); } }").expectSuccess();
        assertEquals("5 7", report(c, c.app("t.MainWiring")));
        assertEquals("6 7", report(c, c.app("t.MainWiring").property("x.size", "6")));
    }

    @Test void reportsEveryProblemAtOnceWithoutValues() throws Exception {
        Compile c = compile();
        c.resource("application.properties", """
                app.max-size=hunter2
                app.mode=slow
                app.hosts=${nowhere}
                app.limit.count=-1
                """);
        ConfigException e = assertThrows(ConfigException.class, () -> c.app("t.MainWiring").start());
        String all = e.getMessage();
        assertTrue(all.contains("app.name: required"), all);
        assertTrue(all.contains("app.max-size: expected a whole number (classpath:application.properties)"), all);
        assertTrue(all.contains("app.mode: expected one of FAST VERY_SAFE"), all);
        assertTrue(all.contains("app.hosts: nothing defines ${nowhere}"), all);
        assertTrue(all.contains("app.limit: rejected: count must not be negative"), all);
        assertFalse(all.contains("hunter2"), all);
        assertTrue(e.problems().size() >= 5, all);
    }

    @Test void circularPlaceholdersAndBadProfileNamesAreRefused() throws Exception {
        Compile c = compile();
        c.resource("application.properties", "app.name=${app.motto}\napp.motto=${app.name}\napp.max-size=1\napp.limit.count=1\n");
        assertTrue(assertThrows(ConfigException.class, () -> c.app("t.MainWiring").start()).getMessage().contains("circular"));
        assertThrows(ConfigException.class, () -> c.app("t.MainWiring").args("--summer.profiles=../etc").start());
    }
}
