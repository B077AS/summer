package io.github.b077as.summer.starter;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.http.Request;
import io.github.b077as.summer.http.ServerListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.SocketAddress;

/**
 * One line per request on the {@code summer.requests} logger when {@code summer.request-log=true}. The query string is left
 * out because it is where secrets end up, and control characters are replaced so a request cannot forge log lines.
 */
@Component
public class RequestLog implements ServerListener {
    private static final Logger LOG = LoggerFactory.getLogger("summer.requests");
    private final boolean enabled;

    public RequestLog(Settings settings) {
        this.enabled = settings.get("summer.request-log", "false").equalsIgnoreCase("true");
    }

    @Override public void requestCompleted(Request request, int status, long durationNanos) {
        if (enabled && LOG.isInfoEnabled()) {
            LOG.info("{} {} {} {}us", request.method(), printable(request.rawPath()), status, durationNanos / 1_000);
        }
    }

    @Override public void requestRejected(SocketAddress remote, int status, String reason) {
        if (enabled) LOG.info("rejected {} from {}: {}", status, remote, printable(reason));
    }

    static String printable(String text) {
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x20 && c < 0x7f) continue;
            if (out == null) out = new StringBuilder(text);
            out.setCharAt(i, '?');
        }
        return out == null ? text : out.toString();
    }
}
