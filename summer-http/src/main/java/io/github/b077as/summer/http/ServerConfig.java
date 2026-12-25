package io.github.b077as.summer.http;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Immutable server settings. <b>Every limit and timeout is finite by default.</b>
 */
public final class ServerConfig {
    final String host;
    final int port;
    final int loops;
    final int backlog;
    final int maxConnections;
    final int maxConnectionsPerAddress;   // 0 = no limit
    final CidrSet unlimitedAddresses;
    final int maxRequestLine;
    final int maxHeaderBytes;
    final int maxHeaderCount;
    final int maxBodyBytes;
    final int maxPipeline;
    final long maxBufferedBytes;
    final boolean http2;
    final Protocol http2Protocol;   // null = our own
    final int maxConcurrentStreams;
    final int maxMessageBytes;
    final int maxUnsentBytes;
    final long headerTimeoutNanos;
    final long bodyTimeoutNanos;
    final long idleTimeoutNanos;
    final long writeTimeoutNanos;
    final long shutdownGraceNanos;
    final ServerListener listener;   // null = none
    final TlsConfig tls;             // null = plaintext only
    final PlaintextPolicy plaintext;
    final CidrSet proxyTrusted;      // null = PROXY protocol off
    final Executor executor;   // null = the server creates (and owns) a virtual-thread-per-request executor

    private ServerConfig(Builder b) {
        int cpus = Math.max(1, Runtime.getRuntime().availableProcessors());
        // Auto (0): with virtual-thread handlers the loop only reads and parses, so FEW loops win: loops + carrier threads must not
        // outnumber the CPUs or p99 explodes (measured: 2 CPUs: 1 loop p99 1.5 ms vs 2 loops 5.0 ms; 4 CPUs: 1 loop 0.8 ms vs 4 loops 2.2 ms).
        // Inline handlers run ON the loop, so one loop per CPU. Only measured on 2 and 4 CPUs so far: re-check on bigger machines.
        loops = b.loops > 0 ? b.loops : (b.executor == null ? Math.max(1, cpus / 4) : cpus);
        host = b.host; port = b.port; backlog = b.backlog; maxConnections = b.maxConnections;
        maxConnectionsPerAddress = b.maxConnectionsPerAddress; unlimitedAddresses = b.unlimitedAddresses;
        maxRequestLine = b.maxRequestLine; maxHeaderBytes = b.maxHeaderBytes; maxHeaderCount = b.maxHeaderCount;
        maxBodyBytes = b.maxBodyBytes; maxPipeline = b.maxPipeline;
        // whatever the setting, one request or message of the largest size has to fit
        maxBufferedBytes = Math.max(b.maxBufferedBytes > 0 ? b.maxBufferedBytes : Runtime.getRuntime().maxMemory() / 4,
                Math.max(2L * maxBodyBytes + 2L * maxHeaderBytes, 2L * b.maxMessageBytes));
        http2 = b.http2; http2Protocol = b.http2Protocol; maxConcurrentStreams = b.maxConcurrentStreams;
        maxMessageBytes = b.maxMessageBytes; maxUnsentBytes = b.maxUnsentBytes;
        headerTimeoutNanos = b.headerTimeout.toNanos(); bodyTimeoutNanos = b.bodyTimeout.toNanos();
        idleTimeoutNanos = b.idleTimeout.toNanos(); writeTimeoutNanos = b.writeTimeout.toNanos();
        shutdownGraceNanos = TimeUnit.NANOSECONDS.convert(b.shutdownGrace);      // as long as can be, if it is longer
        executor = b.executor;
        listener = b.listener;
        tls = b.tls;
        plaintext = b.plaintext;
        proxyTrusted = b.proxyTrusted;
    }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private Builder() { }

        private long maxBufferedBytes;                     // 0 = a quarter of the heap

        private String host = null;                       // all interfaces
        private int port = 8080;
        private int loops = 0;                           // 0 = automatic, see the constructor
        private int backlog = 1024;
        private int maxConnections = 10_000;
        private int maxConnectionsPerAddress;              // 0 = no limit: many people may share one address
        private CidrSet unlimitedAddresses = CidrSet.of();
        private int maxRequestLine = 8 * 1024;
        private int maxHeaderBytes = 16 * 1024;           // request line + all header fields
        private int maxHeaderCount = 100;
        private int maxBodyBytes = 1024 * 1024;
        private int maxPipeline = 16;                      // complete requests queued on one connection
        private boolean http2 = true;
        private Protocol http2Protocol;
        private int maxConcurrentStreams = 100;
        private int maxMessageBytes = 1024 * 1024;
        private int maxUnsentBytes = 1024 * 1024;
        private Duration headerTimeout = Duration.ofSeconds(10);   // first byte of a request -> end of its headers (slowloris)
        private Duration bodyTimeout = Duration.ofSeconds(30);     // end of headers -> end of body
        private Duration idleTimeout = Duration.ofSeconds(60);     // keep-alive connection waiting for a next request
        private Duration writeTimeout = Duration.ofSeconds(30);    // a response that cannot be written (client not reading)
        private Duration shutdownGrace = Duration.ofSeconds(10);
        private Executor executor;                         // null = one virtual thread per request
        private ServerListener listener;
        private TlsConfig tls;
        private PlaintextPolicy plaintext = PlaintextPolicy.REDIRECT;
        private CidrSet proxyTrusted;

        public Builder host(String host) { this.host = host; return this; }
        /** 0 picks a free port; read it back with {@link HttpServer#port()}. */
        public Builder port(int port) { this.port = positive(port, 0, 65535, "port"); return this; }
        /** Number of selector threads (default: one for every four processors, or one for each with an {@link #executor} that runs handlers on them). */
        public Builder loops(int loops) { this.loops = positive(loops, 1, 1024, "loops"); return this; }
        public Builder backlog(int v) { this.backlog = positive(v, 1, 1 << 20, "backlog"); return this; }
        public Builder maxConnections(int v) { this.maxConnections = positive(v, 1, 10_000_000, "maxConnections"); return this; }
        /**
         * Connections one client may have open, so that it cannot take all of {@link #maxConnections}; one more is closed at once.
         * Default: no limit, because an office or a mobile network may share one address. An IPv6 client is its /64. With
         * {@link #proxyProtocol} the client that the proxy names is counted.
         *
         * @param except addresses or ranges that are not counted, such as a reverse proxy, which has everybody's connections
         */
        public Builder maxConnectionsPerAddress(int v, String... except) {
            this.maxConnectionsPerAddress = positive(v, 1, 10_000_000, "maxConnectionsPerAddress");
            this.unlimitedAddresses = CidrSet.of(except);
            return this;
        }
        public Builder maxRequestLine(int v) { this.maxRequestLine = positive(v, 64, 1 << 20, "maxRequestLine"); return this; }
        public Builder maxHeaderBytes(int v) { this.maxHeaderBytes = positive(v, 256, 1 << 22, "maxHeaderBytes"); return this; }
        public Builder maxHeaderCount(int v) { this.maxHeaderCount = positive(v, 1, 10_000, "maxHeaderCount"); return this; }
        public Builder maxBodyBytes(int v) { this.maxBodyBytes = positive(v, 0, Integer.MAX_VALUE - 16, "maxBodyBytes"); return this; }
        public Builder maxPipeline(int v) { this.maxPipeline = positive(v, 1, 1024, "maxPipeline"); return this; }
        /**
         * What the bodies (and unfinished headers) of all requests being received, waiting or handled may take from the heap
         * together. A request that does not fit is answered 503. WebSocket messages being received or handled count as well: one
         * that does not fit closes its socket with 1013. Default: a quarter of the largest heap.
         */
        public Builder maxBufferedBytes(long v) {
            if (v < 1) throw new IllegalArgumentException("maxBufferedBytes must be positive: " + v);
            this.maxBufferedBytes = v;
            return this;
        }
        /** HTTP/2 on the same port: offered through ALPN with TLS, and by prior knowledge (h2c) without. Default on. */
        public Builder http2(boolean v) { this.http2 = v; return this; }
        /** Serves HTTP/2 with another implementation instead of ours; see {@link Protocol}. */
        public Builder http2(Protocol p) { this.http2Protocol = java.util.Objects.requireNonNull(p); return this; }
        /** Requests one HTTP/2 connection may have in work at once. */
        public Builder maxConcurrentStreams(int v) { this.maxConcurrentStreams = positive(v, 1, 10_000, "maxConcurrentStreams"); return this; }
        /** The largest WebSocket message accepted, after decompression. */
        public Builder maxMessageBytes(int v) { this.maxMessageBytes = positive(v, 125, 1 << 28, "maxMessageBytes"); return this; }
        /** What may wait to be written to one WebSocket before the client is disconnected. */
        public Builder maxUnsentBytes(int v) { this.maxUnsentBytes = positive(v, 1024, 1 << 28, "maxUnsentBytes"); return this; }
        public Builder headerTimeout(Duration d) { this.headerTimeout = positive(d, "headerTimeout"); return this; }
        public Builder bodyTimeout(Duration d) { this.bodyTimeout = positive(d, "bodyTimeout"); return this; }
        public Builder idleTimeout(Duration d) { this.idleTimeout = positive(d, "idleTimeout"); return this; }
        public Builder writeTimeout(Duration d) { this.writeTimeout = positive(d, "writeTimeout"); return this; }
        public Builder shutdownGrace(Duration d) { this.shutdownGrace = positive(d, "shutdownGrace"); return this; }
        /**
         * Where handlers run. Default: a new virtual thread per request. {@code Runnable::run} runs handlers on the selector
         * thread: fastest for handlers that never block, and a disaster for ones that do.
         */
        public Builder executor(Executor e) { this.executor = e; return this; }

        /**
         * Serve TLS (HTTPS) on the same port. The first byte of each connection decides: a TLS handshake or plain HTTP. Plain HTTP is then
         * handled according to {@link #plaintext}. TLS requests always run on the connection's own virtual thread, whatever {@link #executor} says.
         */
        public Builder tls(TlsConfig tls) { this.tls = tls; return this; }
        /** What to do with plaintext requests on a TLS-enabled server (default: redirect to https). Ignored without {@link #tls}. */
        public Builder plaintext(PlaintextPolicy p) { this.plaintext = java.util.Objects.requireNonNull(p); return this; }

        /**
         * Accept the HAProxy PROXY protocol (v1 and v2) from these proxies, so {@code Request.remoteAddress()} is the real client.
         * Strict by design: EVERY connection must come from one of these addresses and start with a valid header, otherwise it is dropped
         * (a "treat as direct" fallback would let any client spoof its address). Entries are IP literals or CIDR ranges ("10.0.0.0/8", "127.0.0.1", "fd00::/8").
         */
        public Builder proxyProtocol(String... trustedProxies) {
            if (trustedProxies.length == 0) throw new IllegalArgumentException("PROXY protocol needs at least one trusted proxy address");
            this.proxyTrusted = CidrSet.of(trustedProxies);
            return this;
        }

        /** Observability hook (metrics, access log, tracing). */
        public Builder listener(ServerListener l) { this.listener = l; return this; }

        public ServerConfig build() {
            if (maxHeaderBytes < maxRequestLine) throw new IllegalArgumentException("maxHeaderBytes must be >= maxRequestLine");
            return new ServerConfig(this);
        }

        private static int positive(int v, int min, int max, String what) {
            if (v < min || v > max) throw new IllegalArgumentException(what + " must be in " + min + ".." + max + ": " + v);
            return v;
        }
        private static Duration positive(Duration d, String what) {
            if (d == null || d.isZero() || d.isNegative()) throw new IllegalArgumentException(what + " must be a positive duration (no timeout is not an option)");
            return d;
        }
    }
}
