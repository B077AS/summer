package io.github.b077as.summer.redis;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** What {@code redis.url} says. Its text never holds the password. */
record Address(String host, int port, boolean tls, String user, String password, int database) {
    static Address of(String url, String user, String password) {
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException e) {
            throw wrong("");        // the message of e holds the whole of it
        }
        boolean tls = "rediss".equalsIgnoreCase(uri.getScheme());
        if (!tls && !"redis".equalsIgnoreCase(uri.getScheme())) throw wrong("");
        String host = uri.getHost();
        if (host == null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw wrong(uri.getRawAuthority() != null && uri.getRawAuthority().contains("@") ? ". If the password has other characters than letters and digits, put it into redis.password" : "");
        }
        if (host.startsWith("[")) host = host.substring(1, host.length() - 1);
        String own = uri.getRawUserInfo();
        if (own != null) {
            int colon = own.indexOf(':');
            String name = decoded(colon < 0 ? own : own.substring(0, colon));
            if (user.isEmpty()) user = name;
            if (password.isEmpty() && colon >= 0) password = decoded(own.substring(colon + 1));
        }
        if (!user.isEmpty() && password.isEmpty()) throw new IllegalArgumentException("redis.user needs redis.password");
        String path = uri.getRawPath() == null ? "" : uri.getRawPath().replaceFirst("^/", "");
        if (!path.matches("[0-9]{0,5}")) throw wrong(". What comes after the / is the number of the database");
        return new Address(host, uri.getPort() < 0 ? 6379 : uri.getPort(), tls, user, password, path.isEmpty() ? 0 : Integer.parseInt(path));
    }

    static String decoded(String text) { return URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8); }

    private static IllegalArgumentException wrong(String more) {
        return new IllegalArgumentException("redis.url is redis://host:6379, or rediss://host:6379 with TLS" + more);
    }

    /** The same login and database on another server. */
    Address at(String otherHost, int otherPort) { return new Address(otherHost, otherPort, tls, user, password, database); }

    /** Whether what is sent there stays on this machine. */
    boolean here() { return host.equalsIgnoreCase("localhost") || host.equals("::1") || host.equals("0:0:0:0:0:0:0:1") || host.matches("127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}"); }

    @Override public String toString() { return (host.contains(":") ? "[" + host + "]" : host) + ":" + port; }
}
