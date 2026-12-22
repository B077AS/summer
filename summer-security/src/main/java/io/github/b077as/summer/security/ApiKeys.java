package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Order;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.http.CidrSet;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.web.Unauthorized;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@code @Use(ApiKeys.class)}: a key in the {@code X-API-Key} header ({@code security.api-keys.header}), looked up in the
 * {@link ApiKeyStore}. Make keys with {@link #generate}: show the key once, keep its hash.
 */
@Component
@Order(-950)
@Use({Security.class, Https.class})
public class ApiKeys implements Authenticator {
    private static final Pattern SHAPE = Pattern.compile("key_[A-Za-z0-9_-]{43}");

    /** @param key what the caller keeps, {@code hash} what the application stores */
    public record Key(String key, String hash) {
        @Override public String toString() { return "Key[hidden]"; }
    }

    private final ApiKeyStore store;
    private final Events events;
    private final Https https;
    private final String header;
    private final CidrSet proxies;

    public ApiKeys(ApiKeyStore store, Events events, Https https, @Config("security.api-keys.header") @Default("X-API-Key") String header,
                   @Config("web.forwarded.trusted") @Default("") List<String> proxies) {
        this.store = store;
        this.events = events;
        this.https = https;
        this.header = header;
        this.proxies = Web.proxies(proxies);
    }

    public static Key generate() {
        String key = "key_" + Secrets.random(32);
        return new Key(key, hash(key));
    }

    public static String hash(String key) { return Secrets.sha256(key); }

    @Override public Optional<? extends User> authenticate(Request request) {
        List<String> sent = request.headers().all(header);
        if (sent.isEmpty()) return Optional.empty();
        https.check(request);
        if (sent.size() == 1 && SHAPE.matcher(sent.getFirst()).matches()) {
            Optional<? extends User> user = store.byKeyHash(hash(sent.getFirst()));
            if (user.isPresent()) return user;
        }
        Audit.publish(events, new SecurityEvent.LoginFailed("", "api-key", Web.address(request, proxies)));
        throw new Unauthorized("unknown API key");
    }
}
