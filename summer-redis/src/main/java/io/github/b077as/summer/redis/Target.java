package io.github.b077as.summer.redis;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What {@code redis.url} leads to: one server, or the primary that some Sentinels name.
 *
 * @param server    the server. With Sentinels its host and port are not known yet, only the rest: see {@link Address#at}
 * @param sentinels empty for one server
 * @param primary   what the Sentinels call the primary, or ""
 */
record Target(Address server, List<Address> sentinels, String primary) {
    private static final int SENTINEL_PORT = 26379;
    private static final Pattern URL = Pattern.compile("(?i)(rediss?)-sentinel://(?:([^@/?#]*)@)?([^/@?#]+)/([A-Za-z0-9._-]{1,200})(?:/([0-9]{0,5}))?/?");
    private static final Pattern NODE = Pattern.compile("(?:\\[([0-9A-Fa-f:.%a-z]+)]|([A-Za-z0-9._-]+))(?::([0-9]{1,5}))?");

    static Target of(String url, String user, String password, String sentinelUser, String sentinelPassword) {
        String text = url.strip();
        if (!text.regionMatches(true, 0, "redis-sentinel:", 0, 15) && !text.regionMatches(true, 0, "rediss-sentinel:", 0, 16)) {
            if (!sentinelUser.isEmpty() || !sentinelPassword.isEmpty()) {
                throw new IllegalArgumentException("redis.sentinel.user and redis.sentinel.password are for a redis.url that begins with redis-sentinel://");
            }
            return new Target(Address.of(text, user, password), List.of(), "");
        }
        Matcher found = URL.matcher(text);
        if (!found.matches()) throw wrong();       // without the text: it can hold a password
        boolean tls = found.group(1).equalsIgnoreCase("rediss");
        String own = found.group(2);
        if (own != null) {
            int colon = own.indexOf(':');
            if (user.isEmpty()) user = Address.decoded(colon < 0 ? own : own.substring(0, colon));
            if (password.isEmpty() && colon >= 0) password = Address.decoded(own.substring(colon + 1));
        }
        if (!user.isEmpty() && password.isEmpty()) throw new IllegalArgumentException("redis.user needs redis.password");
        if (!sentinelUser.isEmpty() && sentinelPassword.isEmpty()) throw new IllegalArgumentException("redis.sentinel.user needs redis.sentinel.password");
        List<Address> sentinels = new ArrayList<>();
        for (String each : found.group(3).split(",", -1)) {
            Matcher node = NODE.matcher(each);
            if (!node.matches()) throw wrong();
            int port = node.group(3) == null ? SENTINEL_PORT : Integer.parseInt(node.group(3));
            if (port < 1 || port > 65535) throw wrong();
            Address address = new Address(node.group(1) != null ? node.group(1) : node.group(2), port, tls, sentinelUser, sentinelPassword, 0);
            if (!sentinels.contains(address)) sentinels.add(address);
        }
        if (sentinels.size() > 16) throw new IllegalArgumentException("redis.url names more than 16 Sentinels");
        String database = found.group(5);
        Address server = new Address("", 0, tls, user, password, database == null || database.isEmpty() ? 0 : Integer.parseInt(database));
        return new Target(server, List.copyOf(sentinels), found.group(4));
    }

    boolean sentinel() { return !sentinels.isEmpty(); }

    private static IllegalArgumentException wrong() {
        return new IllegalArgumentException("redis.url for Sentinel is redis-sentinel://host:26379,host:26379,host:26379/name, or rediss-sentinel:// "
                + "with TLS. name is what follows \"sentinel monitor\" in the settings of Sentinel. A password with other characters than "
                + "letters and digits goes into redis.password");
    }
}
