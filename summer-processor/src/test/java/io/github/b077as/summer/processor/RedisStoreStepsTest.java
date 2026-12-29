package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.RedisLink;
import io.github.b077as.summer.redis.Redis;
import io.github.b077as.summer.security.RedisLoginAttempts;
import io.github.b077as.summer.security.RedisRefreshStore;
import io.github.b077as.summer.security.RedisResetStore;
import io.github.b077as.summer.security.RedisSessionStore;
import io.github.b077as.summer.security.SessionStore.Session;
import io.github.b077as.summer.web.HttpError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The stores in Redis do in several steps what a Cluster does not let one script do. Here something else happens before each step
 * of a login or a logout, and a server stops between them, with {@code -Dsummer.test.redis=<url>}.
 */
@Timeout(60)
class RedisStoreStepsTest {
    private final String prefix = "test-steps" + System.nanoTime() + ":";
    private Redis redis;

    private Redis redis() {
        String url = System.getProperty("summer.test.redis");
        Assumptions.assumeTrue(url != null, "no Redis given");
        if (redis == null) redis = new Redis(url, "", "", Duration.ofSeconds(5), prefix, "1MB", System.getProperty("summer.test.redis.trust", ""), false, "", "");
        return redis;
    }

    @AfterEach void clean() {
        if (redis == null) return;
        redis.scan(prefix + "*", keys -> keys.forEach(key -> redis.call("DEL", key)));
        redis.close();
    }

    /** A Redis where something can be done before each question, and which can stop at one. */
    private final class Steps implements RedisLink {
        private Consumer<Integer> before = step -> { };
        private int step;

        Steps on(Consumer<Integer> hook) {
            before = hook;
            step = 0;
            return this;
        }

        Steps stopAt(int at) {
            return on(step -> {
                if (step == at) throw new Failure("the server stops here");
            });
        }

        private <T> T step(Supplier<T> work) {
            before.accept(++step);
            return work.get();
        }

        @Override public String key(String name) { return redis().key(name); }

        @Override public Object call(Object... command) { return step(() -> redis().call(command)); }

        @Override public List<Object> together(List<Object[]> commands) { return step(() -> redis().together(commands)); }

        @Override public Object script(String lua, List<String> keys, Object... arguments) { return step(() -> redis().script(lua, keys, arguments)); }

        @Override public void scan(String pattern, Consumer<List<String>> found) { redis().scan(pattern, found); }

        @Override public Waiting waiting() { return redis().waiting(); }

        @Override public void follow(String p, Consumer<List<String>> changed, Runnable lost) { redis().follow(p, changed, lost); }

        @Override public void failedOver(Runnable then) { redis().failedOver(then); }

        @Override public boolean connected() { return redis().connected(); }

        @Override public void lasting(String what) { redis().lasting(what); }
    }

    private static RedisSessionStore sessions(RedisLink link) { return new RedisSessionStore(link, Duration.ofHours(1), Duration.ofHours(2), 5); }

    private static Session ann() {
        long now = System.currentTimeMillis();
        return new Session("ann", now, now);
    }

    /** How many questions this takes, when nothing happens meanwhile. */
    private int stepsOf(Steps steps, Runnable work) {
        steps.on(step -> { });
        work.run();
        return steps.step;
    }

    @Test void aLogoutBeforeAnyStepOfALogin() {
        var plain = sessions(redis());
        Steps steps = new Steps();
        var login = sessions(steps);
        int count = stepsOf(steps, () -> login.put("first", ann()));
        assertEquals(4, count, "the version, the list, the session, and a look at both again");
        for (int at = 1; at <= count; at++) {
            plain.clear();
            plain.put("old", ann());
            int when = at;
            steps.on(step -> {
                if (step == when) plain.removeAll("ann");
            });
            login.put("new", ann());
            assertNull(plain.get("old"), "at " + at);
            // before the session is listed, the login is the later of the two
            if (at <= 2) assertNotNull(plain.get("new"), "at " + at);
            else assertNull(plain.get("new"), "at " + at);
            assertEquals(plain.get("new") != null, plain.list("ann").containsKey("new"), "what is there is listed, at " + at);
        }
    }

    @Test void aLogoutThatStopsHalfway() {
        var plain = sessions(redis());
        Steps steps = new Steps();
        var logout = sessions(steps);
        for (int at = 2; at <= 3; at++) {
            plain.put("a", ann());
            plain.put("b", ann());
            int when = at;
            steps.stopAt(when);
            assertThrows(HttpError.class, () -> logout.removeAll("ann"));
            steps.on(step -> { });
            logout.removeAll("ann");
            assertNull(plain.get("a"), "tried again, at " + at);
            assertNull(plain.get("b"), "tried again, at " + at);
            assertEquals(Set.of(), plain.list("ann").keySet());
        }
    }

    /** The one that logs out stopped after it named what is to go: a login under way sees that and ends too. */
    @Test void aLogoutThatStopsDuringALogin() {
        var plain = sessions(redis());
        Steps logging = new Steps();
        var login = sessions(logging);
        Steps leaving = new Steps();
        var logout = sessions(leaving);
        leaving.stopAt(2);
        logging.on(step -> {
            if (step == 3) {
                leaving.step = 0;
                assertThrows(HttpError.class, () -> logout.removeAll("ann"));
            }
        });
        login.put("new", ann());
        assertNull(plain.get("new"));
    }

    @Test void aLoginDuringALogout() {
        var plain = sessions(redis());
        Steps steps = new Steps();
        var logout = sessions(steps);
        for (int at = 2; at <= 3; at++) {
            plain.put("old", ann());
            int when = at;
            steps.on(step -> {
                if (step == when) plain.put("late" + when, ann());
            });
            logout.removeAll("ann");
            assertNull(plain.get("old"));
            assertNotNull(plain.get("late" + at), "it began after the logout did");
            assertTrue(plain.list("ann").containsKey("late" + at), "and is listed, so the next logout ends it");
        }
    }

    /** A session remembers how often its user had changed. It must not keep an old number. */
    @Test void theUserChangesBeforeAnyStepOfALogin() {
        var plain = sessions(redis());
        Steps steps = new Steps();
        var login = sessions(steps);
        for (int at = 1; at <= 4; at++) {
            int when = at;
            steps.on(step -> {
                if (step == when) plain.changed("ann");
            });
            login.put("s" + at, ann());
            assertEquals(versionOf("ann"), plain.get("s" + at).version(), "at " + at);
        }
    }

    @Test void removingAndUsingWhatIsBeingRemoved() {
        var plain = sessions(redis());
        Steps steps = new Steps();
        var logout = sessions(steps);
        plain.put("a", ann());
        steps.on(step -> {
            if (step == 2) plain.touch("a", System.currentTimeMillis() + 1000);
        });
        logout.removeAll("ann");
        assertNull(plain.get("a"), "using it does not take the mark away");
        assertEquals(Set.of(), plain.list("ann").keySet());
    }

    @Test void aRevocationBeforeAnyStepOfANewRefreshToken() {
        var plain = new RedisRefreshStore(redis());
        Steps steps = new Steps();
        var login = new RedisRefreshStore(steps);
        long end = System.currentTimeMillis() + 60_000;
        int count = stepsOf(steps, () -> login.create("first", "ann", "h", end));
        assertEquals(3, count, "listed, written, and looked at again");
        for (int at = 1; at <= count; at++) {
            plain.clear();
            int when = at;
            steps.on(step -> {
                if (step == when) plain.revokeAll("ann");
            });
            login.create("new", "ann", "h", end);
            String used = plain.rotate("new", "h", "h2", System.currentTimeMillis());
            if (at == 1) assertEquals("ann", used, "not listed yet: it is the later of the two");
            else assertNull(used, "at " + at);
        }
    }

    @Test void twoResetsAtOnceLeaveOne() {
        var plain = new RedisResetStore(redis());
        Steps steps = new Steps();
        var first = new RedisResetStore(steps);
        long end = System.currentTimeMillis() + 60_000;
        plain.put("ann", "old", end);
        int count = stepsOf(steps, () -> first.put("ann", "one", end));
        for (int at = 1; at <= count; at++) {
            int when = at;
            steps.on(step -> {
                if (step == when) plain.put("ann", "two" + when, end);
            });
            first.put("ann", "one" + at, end);
            long now = System.currentTimeMillis();
            int good = (plain.find("one" + at, now).isPresent() ? 1 : 0) + (plain.find("two" + at, now).isPresent() ? 1 : 0);
            assertEquals(1, good, "at " + at);
            assertTrue(plain.find("old", now).isEmpty());
        }
    }

    private long versionOf(String user) { return Long.parseLong((String) redis().call("GET", redis().key("summer:version:" + user))); }

    /** Its number is the later one everywhere, whichever of two is written last. */
    @Test void twoChangesOfAUserThatCross() {
        var plain = sessions(redis());
        Steps steps = new Steps();
        var first = sessions(steps);
        plain.put("a", ann());
        steps.on(step -> {
            if (step == 3) plain.changed("ann");
        });
        first.changed("ann");
        assertEquals(versionOf("ann"), plain.get("a").version());
    }

    /** As after a failover that lost it, or when it ran out. */
    @Test void aVersionThatWasLostDoesNotComeBack() {
        var plain = sessions(redis());
        plain.put("a", ann());
        plain.changed("ann");
        long before = plain.get("a").version();
        redis().call("DEL", redis().key("summer:version:ann"));
        plain.changed("ann");
        assertTrue(plain.get("a").version() > before);
    }

    /** A reset of a password cannot be asked for again, so it must not be left to whoever stopped. */
    @Test void theNextLoginFinishesALogoutThatStopped() {
        var plain = sessions(redis());
        Steps steps = new Steps();
        var logout = sessions(steps);
        plain.put("old", ann());
        steps.stopAt(2);
        assertThrows(HttpError.class, () -> logout.removeAll("ann"));
        plain.put("new", ann());
        assertNull(plain.get("old"));
        assertEquals(Set.of("new"), plain.list("ann").keySet());

        var tokens = new RedisRefreshStore(redis());
        var revoking = new RedisRefreshStore(steps);
        long end = System.currentTimeMillis() + 60_000;
        tokens.create("old", "ann", "h", end);
        steps.stopAt(2);
        assertThrows(HttpError.class, () -> revoking.revokeAll("ann"));
        tokens.create("new", "ann", "h", end);
        assertNull(tokens.rotate("old", "h", "h2", System.currentTimeMillis()));
    }

    @Test void theLimitHoldsAlsoWhenALoginStopped() {
        var one = new RedisSessionStore(redis(), Duration.ofHours(1), Duration.ofHours(2), 1);
        Steps steps = new Steps();
        var stopping = new RedisSessionStore(steps, Duration.ofHours(1), Duration.ofHours(2), 1);
        one.put("old", ann());
        steps.stopAt(5);        // after it named the old one as over, before that is deleted
        assertThrows(HttpError.class, () -> stopping.put("unfinished", ann()));
        assertNotNull(one.get("old"));
        one.put("new", ann());
        assertNull(one.get("old"));
        assertNotNull(one.get("new"));
    }

    @Test void aResetThatStoppedLeavesNoSecondToken() {
        var plain = new RedisResetStore(redis());
        Steps steps = new Steps();
        var stopping = new RedisResetStore(steps);
        long end = System.currentTimeMillis() + 60_000;
        plain.put("ann", "one", end);
        steps.stopAt(2);
        assertThrows(HttpError.class, () -> stopping.put("ann", "two", end));
        plain.put("ann", "three", end);
        assertTrue(plain.find("one", System.currentTimeMillis()).isEmpty());
        assertFalse(plain.take("one"));
        assertTrue(plain.take("three"));
    }

    /** One that is locked out must not be able to lock the owner of the login out too. */
    @Test void whatIsRefusedForAnAddressDoesNotCountForTheLogin() {
        var plain = new RedisLoginAttempts(redis(), 1);       // 1 of an address with a login, 4 of an address, 20 of a login
        Steps steps = new Steps();
        var guessing = new RedisLoginAttempts(steps, 1);
        for (int address = 0; address < 5; address++) {
            assertEquals(0, plain.attempt("ann", "a" + address, null));
            for (int i = 0; i < 3; i++) {
                String from = "a" + address;
                steps.stopAt(3);        // refused, and it stops before it takes its counts back
                assertThrows(HttpError.class, () -> guessing.attempt("ann", from, null));
            }
        }
        assertEquals(0, plain.attempt("ann", "owner", null));
    }
}
