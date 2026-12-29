package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The order of a start, {@link Started}, and a program that is told to stop while it starts. */
class StartupTest {
    @TempDir Path dir;

    /** A component that notes when it is stopped. */
    private static void part(Container c, Runnable stopped) {
        Object part = c.add("part", new Object(), Object.class);
        c.onStop(part, stopped::run);
    }

    @Test void theServerOpensAfterEveryStartAndTheJobsAfterIt() {
        List<String> order = new ArrayList<>();
        Container app = Summer.builder(c -> {
            c.onJobs("jobs", () -> order.add("jobs"));
            c.onServe("server", () -> order.add("server"));
            c.onStart("first", () -> order.add("first"));
            c.listen(Started.class, 1, false, e -> order.add("started, then"));
            c.listen(Started.class, 0, false, e -> order.add("started"));
            c.onStart("second", () -> order.add("second"));
        }).start();
        app.close();
        assertEquals(List.of("first", "second", "server", "jobs", "started", "started, then"), order);
    }

    @Test void aListenerThatFailsEndsTheStart() {
        List<String> order = new ArrayList<>();
        Summer.Builder broken = Summer.builder(c -> {
            part(c, () -> order.add("stopped"));
            c.listen(Started.class, 0, false, e -> {
                throw new IllegalStateException("broken");
            });
            c.listen(Started.class, 1, false, e -> order.add("not reached"));
        });
        assertEquals("broken",assertThrows(IllegalStateException.class, broken::start).getMessage());
        assertEquals(List.of("stopped"), order);
    }

    @Test void anAsyncListenerThatFailsDoesNotEndTheStart() {
        try (Container app = Summer.builder(c -> c.listen(Started.class, 0, true, e -> {
            throw new IllegalStateException("logged, and no more");
        })).start()) {
            assertEquals(0, app.componentCount());
        }
    }

    // ------------------------------------------------------------------ told to stop while starting

    @Test void aSlowStartIsInterruptedAndStopRuns() throws Exception {
        assertEquals(List.of("starting", "interrupted", "stopped"), child("slow"));
    }

    @Test void nothingMoreIsStarted() throws Exception {
        assertEquals(List.of("starting", "interrupted", "stopped"), child("swallows"));
    }

    @Test void whileComponentsAreBuilt() throws Exception {
        assertEquals(List.of("building", "stopped"), child("building"));
    }

    @Test void whileAListenerOfStartedRuns() throws Exception {
        assertEquals(List.of("listening", "interrupted", "stopped"), child("listening"));
    }

    @Test void anExitFromAStartDoesNotWaitForItself() throws Exception {
        assertEquals(List.of("starting", "stopped at once"), child("exits"));
    }

    @Test void aStartThatIgnoresTheInterruptDoesNotHoldUpTheStop() throws Exception {
        assertEquals(List.of("starting", "stopped"), child("stuck"));
    }

    /** Runs {@link Child} in a Java of its own, which ends itself with 3. The lines it said. */
    private List<String> child(String mode) throws Exception {
        Path log = dir.resolve(mode + ".txt");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                classes(Summer.class) + java.io.File.pathSeparator + classes(StartupTest.class), Child.class.getName(), mode)
                .redirectOutput(log.toFile()).redirectError(dir.resolve(mode + ".err").toFile()).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "still there");
            assertEquals(3, process.exitValue(), () -> read(dir.resolve(mode + ".err")));
            return Files.readAllLines(log);
        } finally {
            process.destroyForcibly().waitFor();
        }
    }

    private static String classes(Class<?> of) throws URISyntaxException {
        return Path.of(of.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private static String read(Path log) {
        try {
            return Files.readString(log);
        } catch (java.io.IOException e) {
            return e.toString();
        }
    }

    static final class Child {
        private static volatile long asked;

        public static void main(String[] args) {
            String mode = args[0];
            Summer.builder(c -> {
                part(c, () -> say(!mode.equals("exits") ? "stopped"
                        : System.nanoTime() - asked < TimeUnit.SECONDS.toNanos(4) ? "stopped at once" : "stopped late"));
                switch (mode) {
                    case "building" -> {
                        say("building");
                        exitSoon();
                        sleepThroughIt();
                    }
                    case "listening" -> {
                        c.listen(Started.class, 0, false, e -> slow("listening"));
                        c.listen(Started.class, 1, false, e -> say("not reached"));
                    }
                    case "exits" -> c.onStart("exits", () -> {
                        say("starting");
                        asked = System.nanoTime();
                        System.exit(3);
                    });
                    case "stuck" -> c.onStart("stuck", () -> {
                        say("starting");
                        exitSoon();
                        while (true) sleepThroughIt();
                    });
                    case "swallows" -> c.onStart("swallows", () -> slow("starting"));
                    default -> c.onStart("slow", () -> {
                        say("starting");
                        exitSoon();
                        try {
                            Thread.sleep(60_000);
                        } catch (InterruptedException e) {
                            say("interrupted");
                            throw e;
                        }
                    });
                }
                if (!mode.equals("listening")) {
                    c.onStart("next", () -> say("not reached"));
                    c.onServe("server", () -> say("not reached"));
                    c.onJobs("jobs", () -> say("not reached"));
                    c.listen(Started.class, 0, false, e -> say("not reached"));
                }
            }).shutdownHook(true).start();
            say("not reached");
        }

        private static void slow(String what) {
            say(what);
            exitSoon();
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                say("interrupted");
            }
        }

        private static void sleepThroughIt() {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException ignored) {
                // as a start that does not care
            }
        }

        /** As Ctrl+C does, which no test can send on every system. */
        private static void exitSoon() {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    return;
                }
                System.exit(3);
            });
        }

        private static void say(String line) {
            System.out.println(line);
            System.out.flush();
        }
    }
}
