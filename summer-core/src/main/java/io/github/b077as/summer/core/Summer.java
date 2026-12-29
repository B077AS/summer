package io.github.b077as.summer.core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Starts an application. In the class that has {@link App}:
 * {@snippet :
 * void main(String[] args) {
 *     Summer.run(args);
 * }
 * }
 * With a web server or scheduled jobs the program stays up when {@code main} ends, until it is told to stop. See {@link Container#keepRunning}.
 */
public final class Summer {
    private static final System.Logger LOG = System.getLogger(Summer.class.getName());

    private static final StackWalker CALLER = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private Summer() { }

    /**
     * Starts the application whose class this is called from. Without {@code args}, options such as {@code --server.port=9000} on
     * the command line are not seen; environment variables and {@code -D} properties are.
     */
    public static Container run(String... args) { return run(CALLER.getCallerClass(), args); }

    /** Starts an application from another class than its own. */
    public static Container run(Class<?> app, String... args) { return run(Generated.wiring(app), args); }

    /** Without the one lookup by name that finds the generated class. */
    public static Container run(Wiring wiring, String... args) {
        DevMode.endWithIt();
        Builder program = builder(wiring).args(args).shutdownHook(true);
        program.banner = true;
        Container app = program.start();
        app.isTheProgram();
        return app;
    }

    /** For tests and embedding: no shutdown hook unless asked for, and it does not keep the program up. */
    public static Builder builder(Class<?> app) { return builder(Generated.wiring(app)); }

    public static Builder builder(Wiring wiring) { return new Builder(wiring); }

    public static final class Builder {
        private final Wiring wiring;
        private String[] args = {};
        private final Map<String, String> overrides = new LinkedHashMap<>();
        private Map<String, String> env = System.getenv();
        private Path directory = Path.of("");
        private boolean hook;
        private boolean banner;

        private Builder(Wiring wiring) { this.wiring = wiring; }

        public Builder args(String... args) { this.args = args.clone(); return this; }

        /** Highest-priority configuration value. */
        public Builder property(String key, String value) { overrides.put(key, value); return this; }

        /** Replaces the process environment (tests). */
        public Builder environment(Map<String, String> env) { this.env = Map.copyOf(env); return this; }

        /** Where external {@code application.properties} files are looked for. */
        public Builder directory(Path directory) { this.directory = directory; return this; }

        public Builder shutdownHook(boolean on) { this.hook = on; return this; }

        public Container start() {
            long t0 = System.nanoTime();
            Settings settings;
            try {
                settings = Settings.load(wiring.getClass().getClassLoader(), directory, env, System.getProperties(), args, overrides);
            } catch (IOException e) {
                throw new WiringException("cannot read configuration: " + e.getMessage(), e);
            }
            if (banner) Banner.show(settings, wiring.getClass().getClassLoader(), LOG);
            Container c = new Container(settings);
            if (hook) c.closeAtExitFrom(Thread.currentThread());      // before anything is built: a stop during a slow start counts too
            try {
                c.within(() -> {
                    wiring.wire(c);
                    if (c.start()) {
                        LOG.log(System.Logger.Level.INFO, "started {0} components in {1} ms{2}", c.componentCount(), (System.nanoTime() - t0) / 1_000_000,
                                settings.profiles().isEmpty() ? "" : ", profiles " + settings.profiles());
                        c.announce();
                    }
                    return null;
                });
            } catch (Throwable e) {
                if (!c.startOver()) c.awaitExit(e);
                c.close();
                if (e instanceof RuntimeException runtime) throw runtime;
                if (e instanceof Error error) throw error;
                throw new WiringException("the application could not start", e);
            }
            if (!c.startOver()) c.awaitExit(null);
            return c;
        }
    }
}
