package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Start;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.web.Client;
import io.github.b077as.summer.web.Forbidden;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Passwords, keys, tokens and session cookies are taken over HTTPS only: ours, or a proxy's that is listed in
 * {@code web.forwarded.trusted} and says so in {@code X-Forwarded-Proto}.
 * <p>
 * Working on your own machine needs nothing: a request from this machine to {@code localhost} is let through, as is an
 * in-process one. For anything else in development, such as a container or a phone on your network, set
 * {@code security.require-https=false}.
 */
@Component
public class Https {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.security");
    private static final Pattern LOCAL_HOST = Pattern.compile("(?:(?:[a-z0-9-]+\\.)*localhost|127(?:\\.\\d{1,3}){3}|\\[::1])(?::\\d{1,5})?");

    private final boolean required;
    private final CidrSet proxies;
    private final AtomicBoolean told = new AtomicBoolean();

    public Https(@Config("security.require-https") @Default("true") boolean required,
                 @Config("web.forwarded.trusted") @Default("") List<String> proxies) {
        this.required = required;
        this.proxies = Web.proxies(proxies);
    }

    @Start
    public void report() {
        if (!required) LOG.log(System.Logger.Level.WARNING, "security: credentials are accepted over plain HTTP (security.require-https=false)");
    }

    void check(Request request) {
        if (!required || Client.of(request, proxies).secure() || onThisMachine(request)) return;
        if (told.compareAndSet(false, true)) {
            LOG.log(System.Logger.Level.WARNING, "security: refused a credential sent over plain HTTP. Behind a proxy that ends TLS, "
                    + "list it in web.forwarded.trusted; in development, set security.require-https=false");
        }
        throw new Forbidden("this needs HTTPS");
    }

    /**
     * The peer alone is not enough: a proxy on this machine makes every request on the internet look local. It has to be
     * asked for by a local name too, with nothing saying it was forwarded.
     */
    private static boolean onThisMachine(Request request) {
        if (request.remoteAddress() == null) return true;   // in process: it crossed no network
        if (!(request.remoteAddress() instanceof InetSocketAddress peer) || peer.getAddress() == null
                || !peer.getAddress().isLoopbackAddress()) {
            return false;
        }
        String host = request.headers().first("Host");
        return host != null && LOCAL_HOST.matcher(host.toLowerCase(Locale.ROOT)).matches()
                && request.headers().first("X-Forwarded-For") == null && request.headers().first("X-Forwarded-Proto") == null
                && request.headers().first("Forwarded") == null && request.headers().first("X-Real-IP") == null;
    }
}
