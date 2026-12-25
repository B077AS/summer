package io.github.b077as.summer.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Live reload for development: {@code mvn summer:dev}. Whenever something under {@code src/main} is saved, it builds with Maven
 * and starts the application again, with {@code pages.dev=true}, so that open pages reload themselves. A build that fails
 * leaves the running application alone.
 *
 * <p>From an IDE, run this class in the application's folder with your main class as the argument.
 * {@code -Dsummer.dev.build="..."} replaces the build command. In a named module, give {@code module/class}.
 */
public final class DevMode {
    private static final System.Logger LOG = System.getLogger(DevMode.class.getName());
    private static final String STARTED_BY = "summer.dev.started-by";

    private final List<String> build;
    private final List<String> application;
    private Process running;
    private boolean ended;
    private boolean restarted;

    private DevMode(List<String> build, List<String> application) {
        this.build = build;
        this.application = new ArrayList<>(application);
        this.application.add(1, "-D" + STARTED_BY + "=" + ProcessHandle.current().pid());
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("give the application's main class, then its arguments");
        String command = System.getProperty("summer.dev.build", "mvn -q compile");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<String> build = windows ? List.of("cmd", "/c", command) : List.of("sh", "-c", command);
        if (new ProcessBuilder(build).inheritIO().start().waitFor() != 0) throw new IllegalStateException("the build failed: " + command);
        run(Path.of(""), build, java(args));
    }

    /**
     * Starts {@code application}, which is built already, and until this thread is interrupted runs {@code build} and starts it
     * again whenever something in {@code folder/src/main} changes.
     */
    public static void run(Path folder, List<String> build, List<String> application) throws IOException, InterruptedException {
        DevMode dev = new DevMode(build, application);
        Thread atExit = new Thread(dev::end);
        Runtime.getRuntime().addShutdownHook(atExit);
        try {
            dev.watch(folder);
        } finally {
            dev.end();
            try {
                Runtime.getRuntime().removeShutdownHook(atExit);
            } catch (IllegalStateException alreadyExiting) {
                // it runs, or has run
            }
        }
    }

    /**
     * An application started by this class ends with it. Stopping Maven from an IDE or a task manager gives it no chance to stop
     * the application, which would keep its port.
     */
    static void endWithIt() {
        Long starter = Long.getLong(STARTED_BY);
        if (starter == null) return;
        ProcessHandle.of(starter).ifPresentOrElse(p -> p.onExit().thenRun(() -> System.exit(0)), () -> System.exit(0));
    }

    private void watch(Path folder) throws IOException, InterruptedException {
        Path sources = folder.resolve("src").resolve("main");
        if (!Files.isDirectory(sources)) throw new IllegalStateException("there is no src/main in " + folder.toAbsolutePath());
        String built = state(sources);
        restart();
        while (true) {
            Thread.sleep(400);
            String now = state(sources);
            if (now.isEmpty() || now.equals(built)) continue;
            built = now;
            LOG.log(System.Logger.Level.INFO, "something changed, building");
            if (new ProcessBuilder(build).directory(folder.toAbsolutePath().toFile()).inheritIO().start().waitFor() == 0) restart();
            else LOG.log(System.Logger.Level.WARNING, "the build failed; what was running still is. Save again to retry");
        }
    }

    /** Changes when a file is added, removed or written. Empty: it could not be read just now. */
    static String state(Path folder) {
        try (Stream<Path> files = Files.walk(folder)) {
            long[] seen = new long[2];
            files.filter(Files::isRegularFile).forEach(f -> {
                try {
                    seen[0]++;
                    seen[1] += Files.getLastModifiedTime(f).toMillis() ^ f.hashCode() * 31L;
                } catch (IOException gone) {
                    // being saved just now: the next look sees it
                }
            });
            return seen[0] + ":" + seen[1];
        } catch (IOException | UncheckedIOException busy) {
            return "";
        }
    }

    /** The command that starts {@code main} the way this program was started. */
    private static List<String> java(String[] main) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        String modules = System.getProperty("jdk.module.path");
        if (modules != null) {
            command.add("--module-path");
            command.add(modules);
        }
        String classPath = System.getProperty("java.class.path");
        if (classPath != null && !classPath.isEmpty()) {
            command.add("-cp");
            command.add(classPath);
        }
        command.add("-Dpages.dev=true");      // not an argument: main() may not take any
        if (main[0].indexOf('/') >= 0) command.add("-m");
        command.addAll(List.of(main));
        return command;
    }

    private synchronized void restart() throws IOException {
        stop();
        if (ended) return;
        running = new ProcessBuilder(application).inheritIO().start();
        if (!restarted) application.add(1, "-Dsummer.banner=off");    // once is enough
        restarted = true;
    }

    private synchronized void end() {
        ended = true;
        stop();
    }

    private synchronized void stop() {
        if (running == null) return;
        running.destroy();
        boolean interrupted = Thread.interrupted();    // it is still waited for: two of them would want the same port
        try {
            if (!running.waitFor(10, TimeUnit.SECONDS)) running.destroyForcibly().waitFor();
        } catch (InterruptedException e) {
            running.destroyForcibly();
            interrupted = true;
        }
        running = null;
        if (interrupted) Thread.currentThread().interrupt();
    }
}
