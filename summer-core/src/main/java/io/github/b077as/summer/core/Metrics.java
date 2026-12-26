package io.github.b077as.summer.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Numbers about the running application, for Prometheus and what reads its format. {@code summer-monitor} makes it a
 * component and serves it at {@code GET /metrics}.
 *
 * <pre>{@code
 * metrics.counter("orders", "country", order.country()).add();
 * metrics.timer("payment").record(took);
 * metrics.gauge("queue_length", queue::size);
 * }</pre>
 *
 * Behind the name come labels, each a name and a value. Every combination of values is a series of its own that stays in
 * memory: a label is a country or a kind, never a user or a number that somebody sends. Past {@value #MAX_SERIES} series of one
 * name, all further ones are counted together, under {@code other}.
 */
public final class Metrics {
    static final int MAX_SERIES = 1000;
    private static final System.Logger LOG = System.getLogger(Metrics.class.getName());
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]*");
    private static final long[] BOUNDS = {5_000_000, 10_000_000, 25_000_000, 50_000_000, 75_000_000, 100_000_000, 250_000_000, 500_000_000,
            750_000_000, 1_000_000_000, 2_500_000_000L, 5_000_000_000L, 7_500_000_000L, 10_000_000_000L};
    private static final String[] LIMITS = {"0.005", "0.01", "0.025", "0.05", "0.075", "0.1", "0.25", "0.5", "0.75", "1", "2.5", "5", "7.5", "10"};

    private enum Kind { COUNTER, GAUGE, HISTOGRAM }

    private static final class Family {
        final Kind kind;
        final List<String> labels;
        final Map<List<String>, Object> series = new ConcurrentHashMap<>();
        volatile boolean full;

        Family(Kind kind, List<String> labels) {
            this.kind = kind;
            this.labels = labels;
        }
    }

    private final Map<String, Family> families = new ConcurrentHashMap<>();
    private final Map<String, String> help = new ConcurrentHashMap<>();

    public Metrics() { }

    /** How often something happened. */
    public static final class Counter {
        private final LongAdder count = new LongAdder();

        private Counter() { }

        public void add() { count.increment(); }

        public void add(long more) {
            if (more < 0) throw new IllegalArgumentException("a counter only goes up: use a gauge");
            count.add(more);
        }
    }

    /** How often something happened and how long it took, in steps from 5 ms to 10 s. */
    public static final class Timer {
        private final LongAdder[] steps = new LongAdder[BOUNDS.length + 1];
        private final LongAdder nanos = new LongAdder();

        private Timer() {
            for (int i = 0; i < steps.length; i++) steps[i] = new LongAdder();
        }

        public void record(Duration took) { record(took.toNanos()); }

        public void record(long nanos) {
            int step = 0;
            while (step < BOUNDS.length && nanos > BOUNDS[step]) step++;
            steps[step].increment();
            this.nanos.add(Math.max(0, nanos));
        }

        /** Does {@code work} and records how long it took, also when it throws. */
        public <T, E extends Exception> T time(Work<T, E> work) throws E {
            long start = System.nanoTime();
            try {
                return work.run();
            } finally {
                record(System.nanoTime() - start);
            }
        }
    }

    /** What {@link Timer#time} does. */
    public interface Work<T, E extends Exception> {
        T run() throws E;
    }

    /** The counter of this name and these labels, made the first time. The name gets {@code _total} at its end. */
    public Counter counter(String name, String... labels) {
        return (Counter) series(ending(name, "_total"), Kind.COUNTER, labels, Counter::new);
    }

    /** A count that is kept somewhere else, read whenever somebody asks. */
    public void counter(String name, DoubleSupplier value, String... labels) { read(ending(name, "_total"), Kind.COUNTER, value, labels); }

    /** The timer of this name and these labels, made the first time. The name gets {@code _seconds} at its end. */
    public Timer timer(String name, String... labels) {
        return (Timer) series(ending(name, "_seconds"), Kind.HISTOGRAM, labels, Timer::new);
    }

    /** A number that goes up and down, read whenever somebody asks. */
    public void gauge(String name, DoubleSupplier value, String... labels) { read(name, Kind.GAUGE, value, labels); }

    /** What a metric is, for whoever looks at it. {@code name} as it is shown, with its ending. */
    public void describe(String name, String text) { help.put(name, text); }

    private static String ending(String name, String unit) { return name.endsWith(unit) ? name : name + unit; }

    private void read(String name, Kind kind, DoubleSupplier value, String[] labels) {
        if (series(name, kind, labels, () -> value) != value) throw new IllegalArgumentException("there is a metric " + name + " with these labels already");
    }

    private Object series(String name, Kind kind, String[] labels, Supplier<Object> make) {
        if (labels.length % 2 != 0) throw new IllegalArgumentException("labels of " + name + " are pairs of a name and a value");
        Family family = families.get(name);
        if (family == null) family = family(name, kind, labels);
        boolean same = family.kind == kind && family.labels.size() == labels.length / 2;
        for (int i = 0; same && i < labels.length; i += 2) same = family.labels.get(i / 2).equals(labels[i]);
        if (!same) throw new IllegalArgumentException("the metric " + name + " is a " + family.kind.name().toLowerCase(java.util.Locale.ROOT) + " with the labels " + family.labels);
        String[] values = new String[labels.length / 2];
        for (int i = 0; i < values.length; i++) values[i] = labels[2 * i + 1] == null ? "" : labels[2 * i + 1];
        List<String> key = List.of(values);
        Object found = family.series.get(key);
        if (found != null) return found;
        if (family.series.size() >= MAX_SERIES) {
            if (!family.full) {
                family.full = true;
                LOG.log(System.Logger.Level.WARNING, "the metric " + name + " has " + MAX_SERIES + " combinations of labels; the rest is counted as \"other\". "
                        + "A label must not be something that has a new value each time");
            }
            key = java.util.Collections.nCopies(values.length, "other");
        }
        return family.series.computeIfAbsent(key, k -> make.get());
    }

    private Family family(String name, Kind kind, String[] labels) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("a metric is named with a-z, 0-9 and _, not \"" + name + "\"");
        List<String> names = new ArrayList<>();
        for (int i = 0; i < labels.length; i += 2) {
            if (!NAME.matcher(labels[i]).matches() || labels[i].equals("le") || names.contains(labels[i])) {
                throw new IllegalArgumentException("a label of " + name + " cannot be named \"" + labels[i] + "\"");
            }
            names.add(labels[i]);
        }
        return families.computeIfAbsent(name, n -> new Family(kind, List.copyOf(names)));
    }

    /** Everything, in the text format of Prometheus, version 0.0.4. */
    public String text() {
        StringBuilder out = new StringBuilder(4096);
        new ConcurrentSkipListMap<>(families).forEach((name, family) -> {
            String about = help.get(name);
            if (about != null) out.append("# HELP ").append(name).append(' ').append(about.replace("\\", "\\\\").replace("\n", "\\n")).append('\n');
            out.append("# TYPE ").append(name).append(' ').append(family.kind.name().toLowerCase(java.util.Locale.ROOT)).append('\n');
            family.series.forEach((values, series) -> {
                String labels = labels(family.labels, values);
                switch (series) {
                    case Counter c -> line(out, name, labels, Long.toString(c.count.sum()));
                    case Timer t -> histogram(out, name, labels, t);
                    default -> {
                        try {
                            line(out, name, labels, number(((DoubleSupplier) series).getAsDouble()));
                        } catch (RuntimeException e) {
                            LOG.log(System.Logger.Level.DEBUG, "the metric " + name + " could not be read", e);
                        }
                    }
                }
            });
        });
        return out.toString();
    }

    private static void histogram(StringBuilder out, String name, String labels, Timer timer) {
        String before = labels.isEmpty() ? "" : labels + ",";
        long nanos = timer.nanos.sum();
        long count = 0;
        for (int i = 0; i < timer.steps.length; i++) {
            count += timer.steps[i].sum();
            line(out, name + "_bucket", before + "le=\"" + (i < LIMITS.length ? LIMITS[i] : "+Inf") + "\"", Long.toString(count));
        }
        line(out, name + "_sum", labels, number(nanos / 1e9));
        line(out, name + "_count", labels, Long.toString(count));
    }

    private static void line(StringBuilder out, String name, String labels, String value) {
        out.append(name);
        if (!labels.isEmpty()) out.append('{').append(labels).append('}');
        out.append(' ').append(value).append('\n');
    }

    private static String number(double value) {
        if (Double.isNaN(value)) return "NaN";
        if (Double.isInfinite(value)) return value > 0 ? "+Inf" : "-Inf";
        return value == Math.rint(value) && Math.abs(value) < 1e15 ? Long.toString((long) value) : Double.toString(value);
    }

    private static String labels(List<String> names, List<String> values) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            out.append(i == 0 ? "" : ",").append(names.get(i)).append("=\"")
                    .append(values.get(i).replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")).append('"');
        }
        return out.toString();
    }
}
