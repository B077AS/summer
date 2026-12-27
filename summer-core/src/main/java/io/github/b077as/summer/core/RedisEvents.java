package io.github.b077as.summer.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** {@code events.store=redis}: through the stream {@code summer:events}. Redis says at once when there is something. */
final class RedisEvents extends SharedEvents {
    /** How long one question waits for the next event. */
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final long LOOK_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** All of a batch or nothing, and without what everybody has had minutes to read. */
    private static final String WRITE = """
            for i = 3, #ARGV, 3 do redis.call('XADD', KEYS[1], '*', 's', ARGV[1], 'n', ARGV[i], 'e', ARGV[i + 1], 'd', ARGV[i + 2]) end
            redis.call('XTRIM', KEYS[1], 'MINID', '~', string.format('%.0f', redis.call('TIME')[1] * 1000 - ARGV[2]))
            redis.call('PEXPIRE', KEYS[1], ARGV[2])""";

    private final RedisLink redis;
    private final String stream;
    private final RedisLink.Waiting own;

    // only the reader's
    private String last;
    private final List<String> ids = new ArrayList<>();
    private long lookedAt = System.nanoTime();

    RedisEvents(RedisLink redis) { this(redis, STALE_NANOS); }

    /** With a time that a test can wait for. */
    RedisEvents(RedisLink redis, long stale) {
        super("Redis", stale);
        this.redis = redis;
        this.stream = redis.key("summer:events");
        this.last = newest();
        this.own = redis.waiting();
    }

    private String newest() {
        List<?> found = (List<?>) redis.call("XREVRANGE", stream, "+", "-", "COUNT", 1);
        return found.isEmpty() ? "0-0" : (String) ((List<?>) found.getFirst()).getFirst();
    }

    @Override void write(List<Waiting> batch) {
        Object[] arguments = new Object[2 + 3 * batch.size()];
        arguments[0] = self;
        arguments[1] = KEEP_NANOS / 1_000_000;
        int i = 2;
        for (Waiting event : batch) {
            arguments[i++] = event.number();
            arguments[i++] = event.name();
            arguments[i++] = event.text();
        }
        redis.script(WRITE, List.of(stream), arguments);
    }

    @Override List<Row> arrived() {
        List<Row> out = new ArrayList<>();
        ids.clear();
        if (!(own.call(WAIT, "XREAD", "COUNT", READ_AT_ONCE, "BLOCK", WAIT.toMillis(), "STREAMS", stream, last) instanceof Map<?, ?> streams)) return out;
        for (Object entry : (List<?>) streams.values().iterator().next()) {
            List<?> pair = (List<?>) entry;
            List<?> fields = (List<?>) pair.getLast();      // s, the sender, n, the number, e, the name, d, the text
            out.add(new Row(ids.size(), (String) fields.get(1), Long.parseLong((String) fields.get(3)), (String) fields.get(5), (String) fields.get(7)));
            ids.add((String) pair.getFirst());
        }
        return out;
    }

    @Override void passed(Row row) { last = ids.get((int) row.id()); }

    /** The ids are times of the server. Another one, after a failure, can be behind: what it takes would never be after the last one. */
    @Override void quiet() {
        long now = System.nanoTime();
        if (now - lookedAt < LOOK_NANOS) return;
        lookedAt = now;
        String newest = newest();
        if (!newest.equals("0-0") && before(newest, last)) {
            LOG.log(System.Logger.Level.WARNING, "events: this is another Redis than before, or its clock was set back: going on from what is there now");
            last = newest;
        }
    }

    static boolean before(String id, String other) {
        String[] a = id.split("-");
        String[] b = other.split("-");
        int byTime = Long.compare(Long.parseLong(a[0]), Long.parseLong(b[0]));
        return byTime < 0 || byTime == 0 && Long.parseLong(a[1]) < Long.parseLong(b[1]);
    }

    /** The question itself waits. */
    @Override long pause() { return 0; }

    @Override void begin() { }

    @Override void end() { own.close(); }
}
