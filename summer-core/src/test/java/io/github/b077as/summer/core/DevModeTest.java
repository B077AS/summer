package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class DevModeTest {
    @TempDir Path folder;

    /** Fails while the source says "broken". */
    public static final class Build {
        public static void main(String[] args) throws Exception {
            Files.writeString(Path.of("built"), "b", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            System.exit(Files.readString(Path.of("src/main/A.java")).equals("broken") ? 1 : 0);
        }
    }

    /** What Summer.run does first. */
    public static final class Follower {
        public static void main(String[] args) throws Exception {
            DevMode.endWithIt();
            System.out.println("up");
            Thread.sleep(60_000);
        }
    }

    /** Writes down its number and stays. */
    public static final class Application {
        public static void main(String[] args) throws Exception {
            Files.writeString(Path.of(args[0]), ProcessHandle.current().pid() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Thread.sleep(60_000);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        while (!condition.getAsBoolean()) Thread.sleep(20);
    }

    private static List<Long> started(Path file) {
        try {
            return Files.exists(file) ? Files.readString(file).lines().map(Long::valueOf).toList() : List.of();
        } catch (Exception beingWritten) {
            return List.of();
        }
    }

    private static boolean runs(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    @Test void theApplicationEndsWhenWhatStartedItWasKilled() throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String path = Path.of(DevModeTest.class.getProtectionDomain().getCodeSource().getLocation().toURI()) + System.getProperty("path.separator")
                + Path.of(DevMode.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process starter = new ProcessBuilder(java, "-cp", path, Application.class.getName(), folder.resolve("starter").toString()).start();
        Process application = new ProcessBuilder(java, "-Dsummer.dev.started-by=" + starter.pid(), "-cp", path, Follower.class.getName()).start();
        assertEquals('u', application.getInputStream().read());
        assertTrue(application.isAlive());
        starter.destroyForcibly();
        assertEquals(0, application.waitFor());
    }

    @Test void aChangeRestartsItAFailedBuildDoesNotAndTheEndStopsIt() throws Exception {
        Path source = Files.createDirectories(folder.resolve("src/main")).resolve("A.java"), log = folder.resolve("started"), builds = folder.resolve("built");
        Files.writeString(source, "fine");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString(), classes = System.getProperty("java.class.path");
        Path testClasses = Path.of(DevModeTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        String path = testClasses + System.getProperty("path.separator") + classes;
        Thread dev = Thread.ofPlatform().daemon().start(() -> {
            try {
                DevMode.run(folder, List.of(java, "-cp", path, Build.class.getName()), List.of(java, "-cp", path, Application.class.getName(), log.toString()));
            } catch (Exception interrupted) {
                // the end of the test
            }
        });
        await(() -> started(log).size() == 1);
        long first = started(log).getFirst();
        assertFalse(Files.exists(builds), "it is built already");

        Files.writeString(source, "changed");
        await(() -> started(log).size() == 2);
        long second = started(log).getLast();
        assertFalse(runs(first), "two would want the same port");

        long before = Files.size(builds);
        Files.writeString(source, "broken");
        await(() -> builds.toFile().length() > before);
        Thread.sleep(700);
        assertTrue(runs(second), "what ran still runs");
        assertEquals(2, started(log).size());

        dev.interrupt();
        dev.join();
        assertFalse(runs(second), "nothing is left behind");
    }
}
