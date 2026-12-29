package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.WiringException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code Summer.run} finds the application by itself. */
class StartTest {
    @TempDir Path dir;

    private static final String NAME = "@Component public class Name { public final String is; public Name(@Config(\"app.name\") @Default(\"none\") String is) { this.is = is; } }";

    private Compile compile(String... sources) throws Exception { return new Compile(dir.resolve("c" + System.nanoTime())).sources("t", sources).expectSuccess(); }

    /** As the java command does: an instance of the class, and its main. */
    private static void main(Class<?> type, Object... args) throws Exception {
        var main = args.length == 0 ? type.getDeclaredMethod("main") : type.getDeclaredMethod("main", String[].class);
        main.setAccessible(true);
        try {
            main.invoke(type.getConstructor().newInstance(), args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception x) throw x;
            throw e;
        }
    }

    private static void started(Compile c, String in, String name) throws Exception {
        try (Container app = (Container) c.type(in).getField("app").get(null)) {
            Object component = app.get(c.type("t.Name"));
            assertEquals(name, component.getClass().getField("is").get(component));
        }
    }

    @Test void theClassThatCallsRunIsTheApplication() throws Exception {
        Compile c = compile(NAME, """
                @App public class Main {
                    public static Container app;
                    void main() { app = Summer.run(); }
                }
                """);
        main(c.type("t.Main"));
        started(c, "t.Main", "none");
    }

    private static String logged(Compile c) throws Exception {
        var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(Container.class);
        var said = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        said.start();
        log.addAppender(said);
        try {
            main(c.type("t.Main"));
            ((Container) c.type("t.Main").getField("app").get(null)).close();
        } finally {
            log.detachAppender(said);
        }
        return String.join("\n", said.list.stream().map(e -> e.getFormattedMessage()).toList());
    }

    @Test void routesThatNothingServesAreReported() throws Exception {
        String web = "import io.github.b077as.summer.web.*; ", run = "public class Main { public static Container app; void main() { app = Summer.run(); } }";
        String api = web + "@Controller public class Api { @Get(\"/a\") String a() { return \"a\"; } }";
        assertTrue(logged(compile("@App " + run, api)).contains("nothing serves the routes of Api: add @Use(ServerModule.class)"));
        // the application has a server of its own, or none is wanted
        assertFalse(logged(compile("@App " + run, api, "@Component public class Own { public Own(io.github.b077as.summer.http.Handler h) { } }")).contains("nothing serves"));
        assertFalse(logged(compile("@App " + run, NAME)).contains("nothing serves"));
    }

    @Test void argumentsArePassedOn() throws Exception {
        Compile c = compile(NAME, """
                @App public class Main {
                    public static Container app;
                    void main(String[] args) { Runnable inside = () -> app = Summer.run(args); inside.run(); }
                }
                """);
        main(c.type("t.Main"), (Object) new String[] {"--app.name=given"});
        started(c, "t.Main", "given");
    }

    @Test void anotherClassCanStartIt() throws Exception {
        Compile c = compile(NAME, "@App public class Main { }", """
                public class Launcher {
                    public static Container app;
                    void main(String[] args) { app = Summer.run(Main.class, args); }
                }
                """);
        main(c.type("t.Launcher"), (Object) new String[] {"--app.name=launched"});
        started(c, "t.Launcher", "launched");
        try (Container app = Summer.builder(c.type("t.Main")).property("app.name", "built").start()) {
            Object component = app.get(c.type("t.Name"));
            assertEquals("built", component.getClass().getField("is").get(component));
        }
    }

    @Test void anApplicationInsideAnotherClass() throws Exception {
        Compile c = compile(NAME, """
                public class Outer {
                    public static Container app;
                    @App public static class Inner$One { void main() { app = Summer.run(); } }
                }
                """);
        main(c.type("t.Outer$Inner$One"));
        started(c, "t.Outer", "none");
    }

    @Test void aClassThatIsNoApplicationSaysWhatToDo() throws Exception {
        Compile c = compile("@App public class Main { }", "public class Launcher { void main() { Summer.run(); } }");
        String said = assertThrows(WiringException.class, () -> main(c.type("t.Launcher"))).getMessage();
        assertTrue(said.startsWith("t.Launcher cannot be started") && said.contains("Summer.run(ThatClass.class, args)"), said);
    }

    /** A native image finds the generated class only if it was told of it. */
    @Test void aNativeImageKnowsTheGeneratedClass() throws Exception {
        Compile c = compile("@App public class Main { }");
        assertTrue(Files.readString(c.out.resolve("META-INF/native-image/summer/t.MainWiring-start/reflect-config.json"))
                .contains("{\"name\": \"t.MainWiring\", \"methods\": [{\"name\": \"<init>\", \"parameterTypes\": []}]}"));
    }

    @Test void theServerOpensAfterEveryStart() throws Exception {
        // it takes the server, so it is built and started after it: the port is still closed then
        String check = """
                @Component public class Check {
                    public boolean open, openWhenStarted;
                    private final io.github.b077as.summer.starter.WebServer server;
                    public Check(io.github.b077as.summer.starter.WebServer server) { this.server = server; }
                    @PostInit public void check() { open = server.port().isPresent(); }
                    @On public void ready(Started event) { openWhenStarted = server.port().isPresent(); }
                }
                """;
        Compile c = compile("@App @Use(io.github.b077as.summer.starter.ServerModule.class) public class Main { }", HELLO, check);
        try (Container app = Summer.builder(c.type("t.Main")).property("server.port", "0").start()) {
            Object component = app.get(c.type("t.Check"));
            assertFalse((boolean) component.getClass().getField("open").get(component), "open during @PostInit");
            assertTrue((boolean) component.getClass().getField("openWhenStarted").get(component), "closed at Started");
        }
    }

    // ------------------------------------------------------------------ how long the program lasts

    private static final String MAIN = """
            public class Main {
                void main(String[] args) throws Exception {
                    Container app = Summer.run(args);
                    if (args.length > 0 && args[0].equals("close")) Thread.ofVirtual().start(() -> {
                        try { Thread.sleep(300); } catch (InterruptedException e) { }
                        app.close();
                    });
                    System.out.println("main ended");
                }
            }
            """;
    private static final String SERVER = "@App @Use(io.github.b077as.summer.starter.ServerModule.class) " + MAIN;
    private static final String HELLO = "@io.github.b077as.summer.web.Controller public class Hello { @io.github.b077as.summer.web.Get(\"/\") public String hello() { return \"hi\"; } }";
    private static final String JOBS = "@App @Use(io.github.b077as.summer.scheduler.Scheduler.class) " + MAIN;
    private static final String JOB = "@Component public class Job { @io.github.b077as.summer.scheduler.Every(\"1h\") public void work() { } }";

    /** Runs t.Main in a Java of its own. Whether it was still there well after main had ended. */
    private boolean stays(Compile c, String... args) throws Exception {
        Path classPath = Files.writeString(c.out.resolve("cp.txt"), "-cp \"" + (c.out + java.io.File.pathSeparator + System.getProperty("java.class.path")).replace("\\", "\\\\") + "\"");
        var command = new java.util.ArrayList<>(java.util.List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + classPath, "t.Main"));
        command.addAll(java.util.List.of(args));
        Path log = c.out.resolve("log" + System.nanoTime() + ".txt");
        Process process = new ProcessBuilder(command).directory(c.out.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            for (int i = 0; i < 600 && process.isAlive() && !Files.readString(log).contains("main ended"); i++) Thread.sleep(50);
            assertTrue(Files.readString(log).contains("main ended"), () -> read(log));
            if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) return true;
            assertEquals(0, process.exitValue(), () -> read(log));
            return false;
        } finally {
            process.destroyForcibly().waitFor();
        }
    }

    private static String read(Path log) {
        try {
            return Files.readString(log);
        } catch (java.io.IOException e) {
            return e.toString();
        }
    }

    @Test void aWebServerKeepsTheProgramUpUntilItIsClosed() throws Exception {
        Compile c = compile(SERVER, HELLO);
        assertTrue(stays(c, "--server.port=0"));
        assertFalse(stays(c, "close", "--server.port=0"), "closed, and still there");
        assertFalse(stays(c, "--server.enabled=false"), "there is no server");
    }

    @Test void jobsKeepTheProgramUp() throws Exception {
        assertTrue(stays(compile(JOBS, JOB)));
        assertFalse(stays(compile(JOBS)), "there are no jobs");
    }

    @Test void aToolEndsWithMain() throws Exception {
        Compile c = compile("@App " + MAIN, NAME);
        assertFalse(stays(c));
        assertTrue(stays(c, "--summer.keep-alive=true"));
        assertFalse(stays(c, "close", "--summer.keep-alive=true"));
    }

    /** As when it is told to stop while it is closing already: Java would not wait for that. */
    @Test void anExitWhileTheApplicationClosesWaitsForIt() throws Exception {
        Compile c = compile("""
                @App public class Main {
                    void main(String[] args) throws Exception {
                        Container app = Summer.run(args);
                        Thread.ofPlatform().daemon().start(app::close);
                        Thread.sleep(300);
                        System.out.println("main ended");
                        System.exit(0);
                    }
                }
                """, """
                @Component public class Slow {
                    @PreDispose public void stop() throws Exception {
                        Thread.sleep(1500);
                        java.nio.file.Files.writeString(java.nio.file.Path.of("closed.txt"), "");
                    }
                }
                """);
        assertFalse(stays(c));
        assertTrue(Files.exists(c.out.resolve("closed.txt")), "cut off");
    }

    @Test void aComponentCanKeepTheProgramUp() throws Exception {
        String reader = "@Component public class Reader { @PostInit public void start() { Container.keepRunning(); } ";
        assertTrue(stays(compile("@App " + MAIN, reader + "}")));
        assertFalse(stays(compile("@App " + MAIN, reader + "@PreDispose public void stop() { throw new AssertionError(\"broken\"); } }"), "close"), "a stop that fails must not hold it");
    }
}
