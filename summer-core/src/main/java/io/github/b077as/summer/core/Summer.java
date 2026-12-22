package io.github.b077as.summer.core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Starts an application: {@code Summer.run(new MainWiring(), args).await();} */
public final class Summer {
    private static final System.Logger LOG = System.getLogger(Summer.class.getName());

    private Summer() { }

    public static Container run(Wiring wiring, String... args) {
        return builder(wiring).args(args).shutdownHook(true).start();
    }

    /** For tests and embedding: no shutdown hook unless asked for. */
    public static Builder builder(Wiring wiring) { return new Builder(wiring); }

    public static final class Builder {
        private final Wiring wiring;
        private String[] args = {};
        private final Map<String, String> overrides = new LinkedHashMap<>();
        private Map<String, String> env = System.getenv();
        private Path directory = Path.of("");
        private boolean hook;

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
            Container c = new Container(settings);
            try {
                c.within(() -> {
                    wiring.wire(c);
                    c.start();
                    return null;
                });
            } catch (RuntimeException | Error e) {
                c.close();
                throw e;
            } catch (Exception e) {
                c.close();
                throw new WiringException("the application could not start", e);
            }
            if (hook) {
                Thread h = new Thread(c::close, "summer-shutdown");
                Runtime.getRuntime().addShutdownHook(h);
                c.shutdownHook(h);
            }
            LOG.log(System.Logger.Level.INFO, "started {0} components in {1} ms{2}", c.componentCount(), (System.nanoTime() - t0) / 1_000_000,
                    settings.profiles().isEmpty() ? "" : ", profiles " + settings.profiles());
            return c;
        }
    }
}
