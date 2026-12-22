package io.github.b077as.summer.security;

import java.util.ArrayList;
import java.util.List;

/**
 * Path rules, read in the order written; the first whose pattern matches is the only one that counts. In a pattern,
 * {@code *} stands for one segment and a final {@code **} for any number of them, none included.
 *
 * <pre>{@code
 * rules.open("/", "/index.html", "/css/**", "/health");
 * rules.group("/admin/**").role("admin");
 * }</pre>
 */
public final class Rules {
    private final List<Rule> list;
    private final String site;

    Rules() { this(new ArrayList<>(), null); }

    private Rules(List<Rule> list, String site) {
        this.list = list;
        this.site = site;
    }

    /**
     * Rules for one further `@Site` only. Outside this, `group` counts on every site, being a restriction, and
     * `open` on the main site only, so that opening a path there opens nothing elsewhere.
     */
    public Rules site(String name) {
        return new Rules(list, java.util.Objects.requireNonNull(name));
    }

    /** No login is needed here. A route's own {@code @Allow} or {@code @Can} still applies. */
    public Rules open(String... patterns) {
        for (String pattern : patterns) list.add(new Rule(new PathPattern(pattern), true, site));
        return this;
    }

    /** A login is needed here, plus whatever the returned group is told. A route marked {@code @Public} needs no login. */
    public Group group(String pattern) {
        Rule rule = new Rule(new PathPattern(pattern), false, site);
        list.add(rule);
        return new Group(rule);
    }

    /** One path rule being written. */
    public static final class Group {
        private final Rule rule;

        private Group(Rule rule) { this.rule = rule; }

        /** The caller needs one of these roles, {@code @Public} routes included. */
        public Group role(String... any) {
            if (any.length == 0 || !rule.roles.isEmpty()) throw new IllegalStateException("name the roles of " + rule.pattern + " in one role() call");
            rule.roles = List.of(any);
            return this;
        }

        /**
         * The caller has to have been identified by one of these, so that an API key opens no dashboard and a browser
         * session no service API: {@code .by(Sessions.class)}, {@code .by(ApiKeys.class)}.
         */
        public Group by(Class<?>... authenticators) {
            if (authenticators.length == 0 || !rule.by.isEmpty()) throw new IllegalStateException("name them in one by() call: " + rule.pattern);
            rule.by = List.of(authenticators);
            return this;
        }

        /** The caller needs this permission, {@code @Public} routes included. */
        public Group can(String permission) {
            if (permission.isBlank() || !rule.permission.isEmpty()) throw new IllegalStateException("one permission per group: " + rule.pattern);
            rule.permission = permission;
            return this;
        }
    }

    static final class Rule {
        final PathPattern pattern;
        final boolean open;
        List<String> roles = List.of();
        String permission = "";
        List<Class<?>> by = List.of();

        /** The site it was written for, or null. */
        final String site;

        private Rule(PathPattern pattern, boolean open, String site) {
            this.pattern = pattern;
            this.open = open;
            this.site = site;
        }
    }

    List<Rule> list() { return List.copyOf(list); }
}
