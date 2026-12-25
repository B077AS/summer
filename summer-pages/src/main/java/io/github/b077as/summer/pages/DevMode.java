package io.github.b077as.summer.pages;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Live reload for development: {@code java ... io.github.b077as.summer.pages.DevMode sample.NotesApp}, started in the
 * application's folder (from an IDE: run this class with your main class as the argument). Whenever something under
 * {@code src/main} is saved, it builds with Maven, starts the application again with {@code pages.dev=true}, and open
 * pages reload themselves. A build that fails leaves the running application alone. {@code -Dpages.build="..."} replaces
 * the build command. In a named module, give {@code module/class}.
 */
public final class DevMode {
    private static final System.Logger LOG = System.getLogger(DevMode.class.getName());

    private Process application;

    private DevMode() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException("give the application's main class, then its arguments");
        new DevMode().run(args);
    }

    private void run(String[] args) throws Exception {
        Runtime.getRuntime().addShutdownHook(new Thread(this::stop));
        Path sources = Path.of("src", "main");
        if (!Files.isDirectory(sources)) throw new IllegalStateException("start this in the application's folder: there is no src/main here");
        String built = "";
        while (true) {
            String now = state(sources);
            if (!now.equals(built)) {
                built = now;
                if (build()) {
                    stop();
                    start(args);
                } else {
                    LOG.log(System.Logger.Level.WARNING, "the build failed; what was running still is. Save again to retry");
                }
            }
            Thread.sleep(400);
        }
    }

    /** Changes when a file is added, removed or written. */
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

    private static boolean build() throws IOException, InterruptedException {
        String command = System.getProperty("pages.build", "mvn -q compile");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<String> shell = windows ? List.of("cmd", "/c", command) : List.of("sh", "-c", command);
        return new ProcessBuilder(shell).inheritIO().start().waitFor() == 0;
    }

    private synchronized void start(String[] args) throws IOException {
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
        if (args[0].indexOf('/') >= 0) command.add("-m");
        command.addAll(List.of(args));
        application = new ProcessBuilder(command).inheritIO().start();
    }

    private synchronized void stop() {
        if (application == null) return;
        application.destroy();
        try {
            if (!application.waitFor(10, TimeUnit.SECONDS)) application.destroyForcibly().waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        application = null;
    }
}
