package io.github.b077as.summer.scheduler;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The scheduler in a program that has no Summer container. */
class StandaloneTest {
    public record Letter(String to) { }

    static final class Post extends OneShot<Letter> {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final CountDownLatch done = new CountDownLatch(1);

        @Override public void run(Letter letter) {
            sent.add(letter.to());
            if (letter.to().isEmpty()) throw new IllegalArgumentException("to nobody");
            done.countDown();
        }
    }

    @Test void runsInMemory() throws Exception {
        Post post = new Post();
        CountDownLatch ticked = new CountDownLatch(2);
        try (Jobs jobs = Jobs.builder().repeat("tick", "every 1s", ticked::countDown).oneShot("post", Letter.class, post).start()) {
            post.now("a", new Letter("ann"));
            assertTrue(post.done.await(5, TimeUnit.SECONDS));
            assertTrue(ticked.await(5, TimeUnit.SECONDS));
            assertEquals(2, jobs.list().size());
        }
        long after = ticked.getCount();
        Thread.sleep(1200);
        assertEquals(after, ticked.getCount(), "closed is closed");
    }

    @Test void runsOnADatabaseThatOutlivesIt() {
        String url = TestDb.h2();
        Post first = new Post();
        try (Jobs jobs = Jobs.builder().database(new TestDb(url)).set("scheduler.manual", "true").oneShot("post", Letter.class, first).start()) {
            first.in("a", Duration.ofMillis(1), new Letter("ann"));
            assertEquals(1, jobs.list().getFirst().waiting());
        }
        Post second = new Post();
        try (Jobs jobs = Jobs.builder().database(new TestDb(url)).set("scheduler.manual", "true").oneShot("post", Letter.class, second).start()) {
            jobs.advance(Duration.ofSeconds(1));
            assertEquals(List.of("ann"), second.sent);
        }
        assertEquals(List.of(), first.sent);
    }

    @Test void failuresAreHeardAndAListenerThatThrowsHarmsNothing() {
        Post post = new Post();
        AtomicInteger heard = new AtomicInteger();
        try (Jobs jobs = Jobs.builder().set("scheduler.manual", "true").onFailure(f -> {
            heard.incrementAndGet();
            throw new IllegalStateException("the listener's own trouble");
        }).oneShot("post", Letter.class, JobOptions.NONE.retry(1, "1s").lock("door"), post).start()) {
            post.now("a", new Letter(""));
            jobs.advance(Duration.ofMinutes(1));
            assertEquals(2, heard.get());
            assertEquals(Optional.of(JobState.FAILED), post.state("a"));
            post.now("b", new Letter("bob"));
            jobs.advance(Duration.ZERO);
            assertEquals("bob", post.sent.getLast(), "the lock was given back");
        }
    }

    @Test void aKeyWritesNoLinesOfItsOwnIntoALog() {
        assertEquals("ann", Jobs.printed("ann"));
        assertEquals("a??ERROR forged?b", Jobs.printed("a\r\nERROR forged\u2028b"));
    }

    @Test void mistakesAreRefusedBeforeAnythingRuns() {
        Jobs.Builder jobs = Jobs.builder();
        assertThrows(IllegalArgumentException.class, () -> jobs.repeat("a", "each 10m", () -> { }));
        assertThrows(IllegalArgumentException.class, () -> jobs.repeat("a", "every 10m", JobOptions.NONE.overlap().lock("x"), () -> { }));
        assertThrows(IllegalArgumentException.class, () -> jobs.oneShot("a", Letter.class, JobOptions.NONE.overlap(), new Post()));
        assertThrows(IllegalArgumentException.class, () -> jobs.set("zone", "UTC"));
        assertThrows(IllegalArgumentException.class, () -> Jobs.builder().repeat("#lock", "every 10m", () -> { }).start());
        assertThrows(IllegalStateException.class, () -> Jobs.builder().repeat("a", "every 10m", () -> { }).repeat("a", "every 5m", () -> { }).start());
        assertThrows(IllegalStateException.class, () -> new Post().now("a", new Letter("early")), "not started");
    }
}
