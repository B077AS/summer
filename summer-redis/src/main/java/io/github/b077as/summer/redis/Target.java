package io.github.b077as.summer.redis;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What {@code redis.url} leads to: one server, the primary that some Sentinels name, or a Cluster.
 *
 * @param server    the server. With Sentinels or a Cluster its host and port are not known yet, only the rest: see {@link Address#at}
 * @param sentinels empty unless Sentinel
 * @param primary   what the Sentinels call the primary, or ""
 * @param cluster   the servers of a Cluster to ask first. Empty unless Cluster
 */
record Target(Address server, List<Address> sentinels, String primary, List<Address> cluster) {
    private static final int SENTINEL_PORT = 26379;
    private static final int PORT = 6379;
    private static final Pattern URL = Pattern.compile("(?i)(rediss?)-sentinel://(?:([^@/?#]*)@)?([^/@?#]+)/([A-Za-z0-9._-]{1,200})(?:/([0-9]{0,5}))?/?");
    private static final Pattern CLUSTER = Pattern.compile("(?i)(rediss?)-cluster://(?:([^@/?#]*)@)?([^/@?#]+)/?");
    private static final Pattern NODE = Pattern.compile("(?:\\[([0-9A-Fa-f:.%a-z]+)]|([A-Za-z0-9._-]+))(?::([0-9]{1,5}))?");

    static Target of(String url, String user, String password, String sentinelUser, String sentinelPassword) {
        String text = url.strip();
        boolean sentinel = begins(text, "redis-sentinel:") || begins(text, "rediss-sentinel:");
        if (!sentinel && (!sentinelUser.isEmpty() || !sentinelPassword.isEmpty())) {
            throw new IllegalArgumentException("redis.sentinel.user and redis.sentinel.password are for a redis.url that begins with redis-sentinel://");
        }
        boolean cluster = begins(text, "redis-cluster:") || begins(text, "rediss-cluster:");
        if (!sentinel && !cluster) return new Target(Address.of(text, user, password), List.of(), "", List.of());
        Matcher found = (sentinel ? URL : CLUSTER).matcher(text);
        if (!found.matches()) throw wrong(sentinel);       // without the text: it can hold a password
        boolean tls = found.group(1).equalsIgnoreCase("rediss");
        String own = found.group(2);
        if (own != null) {
            int colon = own.indexOf(':');
            if (user.isEmpty()) user = Address.decoded(colon < 0 ? own : own.substring(0, colon));
            if (password.isEmpty() && colon >= 0) password = Address.decoded(own.substring(colon + 1));
        }
        if (!user.isEmpty() && password.isEmpty()) throw new IllegalArgumentException("redis.user needs redis.password");
        if (sentinel) {
            if (!sentinelUser.isEmpty() && sentinelPassword.isEmpty()) throw new IllegalArgumentException("redis.sentinel.user needs redis.sentinel.password");
            List<Address> sentinels = nodes(found.group(3), SENTINEL_PORT, tls, sentinelUser, sentinelPassword, true);
            if (sentinels.size() > 16) throw new IllegalArgumentException("redis.url names more than 16 Sentinels");
            String database = found.group(5);
            Address server = new Address("", 0, tls, user, password, database == null || database.isEmpty() ? 0 : Integer.parseInt(database));
            return new Target(server, sentinels, found.group(4), List.of());
        }
        List<Address> seeds = nodes(found.group(3), PORT, tls, user, password, false);
        if (seeds.size() > 32) throw new IllegalArgumentException("redis.url names more than 32 servers of the Cluster: a few are enough, the others are found");
        return new Target(new Address("", 0, tls, user, password, 0), List.of(), "", seeds);
    }

    private static boolean begins(String text, String with) { return text.regionMatches(true, 0, with, 0, with.length()); }

    private static List<Address> nodes(String list, int usual, boolean tls, String user, String password, boolean sentinel) {
        List<Address> out = new ArrayList<>();
        for (String each : list.split(",", -1)) {
            Matcher node = NODE.matcher(each);
            if (!node.matches()) throw wrong(sentinel);
            int port = node.group(3) == null ? usual : Integer.parseInt(node.group(3));
            if (port < 1 || port > 65535) throw wrong(sentinel);
            Address address = new Address(node.group(1) != null ? node.group(1) : node.group(2), port, tls, user, password, 0);
            if (!out.contains(address)) out.add(address);
        }
        return List.copyOf(out);
    }

    boolean sentinel() { return !sentinels.isEmpty(); }

    boolean clustered() { return !cluster.isEmpty(); }

    /** The addresses that redis.url itself names. */
    List<Address> named() { return sentinel() ? sentinels : clustered() ? cluster : List.of(server); }

    private static IllegalArgumentException wrong(boolean sentinel) {
        if (!sentinel) {
            return new IllegalArgumentException("redis.url for a Cluster is redis-cluster://host:6379,host:6379,host:6379, or rediss-cluster:// with TLS. "
                    + "A Cluster has no databases, so nothing follows the last port. A password with other characters than letters and digits goes into redis.password");
        }
        return new IllegalArgumentException("redis.url for Sentinel is redis-sentinel://host:26379,host:26379,host:26379/name, or rediss-sentinel:// "
                + "with TLS. name is what follows \"sentinel monitor\" in the settings of Sentinel. A password with other characters than "
                + "letters and digits goes into redis.password");
    }
}
