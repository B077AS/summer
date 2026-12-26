package io.github.b077as.summer.security;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What the log says about access when an application starts: one short line, however large the application is. */
class StartLogTest {
    private static List<String> routes(int count) { return IntStream.range(0, count).mapToObj(i -> "GET /" + i).toList(); }

    @Test void whereLoginIsTheRuleTheExceptionsAreNamed() {
        assertEquals("security: 3 routes, 3 require login, 0 public", SecurityGuard.summary(3, List.of(), false));
        assertEquals("security: 5 routes, 3 require login, 2 public: GET /0, GET /1", SecurityGuard.summary(5, routes(2), false));
        assertEquals("security: 1 route, 0 require login, 1 public: GET /0", SecurityGuard.summary(1, routes(1), false));
    }

    @Test void aLongListIsCut() {
        assertEquals("security: 900 routes, 889 require login, 11 public: " + String.join(", ", routes(10)) + " and 1 more (all of them at DEBUG)",
                SecurityGuard.summary(900, routes(11), false));
    }

    @Test void wherePublicIsTheRuleNoneIsNamed() {
        assertEquals("security: 14 routes, all public (security.default=public)", SecurityGuard.summary(14, routes(14), true));
        assertEquals("security: 14 routes, 2 require login, 12 public (security.default=public)", SecurityGuard.summary(14, routes(12), true));
    }
}
