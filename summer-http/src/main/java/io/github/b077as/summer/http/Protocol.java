package io.github.b077as.summer.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.time.Duration;

/**
 * A replacement for the engine's own HTTP/2, set with {@link ServerConfig.Builder#http2(Protocol)}: the way out if ours ever
 * proves too costly to keep safe. The engine still accepts the connection, does TLS and ALPN, recognises the h2c preface,
 * checks every request, runs the handler and decides what the response is. The implementation only speaks the protocol.
 * <p>
 * What becomes the implementation's job, and is <b>not</b> done for it: framing, header compression, flow control, the limits
 * in {@link Limits} while bytes arrive, its deadlines ({@link Session#sweep}), protection against floods such as Rapid Reset,
 * and GOAWAY while the server drains.
 */
@FunctionalInterface
public interface Protocol {

    /** Called once for each HTTP/2 connection, on the virtual thread that then calls {@link Session#run}. */
    Session serve(Host host) throws IOException;

    /** One connection. */
    interface Session {
        /** Serves the connection with blocking code until it ends. The engine closes the socket afterwards. */
        void run() throws IOException;

        /** Called every 250 ms or so, from another thread: enforce deadlines here. Must not block. */
        default void sweep(long nanoTime) { }

        /** From any thread: stop now. */
        void abort();
    }

    /** What the engine offers to one connection. */
    interface Host {
        /** The client's bytes, the h2c preface included. One thread reads. */
        InputStream in();

        /** To the client. Every write is sent at once, so write whole frames, several together where possible. */
        OutputStream out();

        /** The client, or the one a trusted proxy named. */
        SocketAddress remote();

        /** Null for h2c. */
        TlsInfo tls();

        Limits limits();

        /** True while the server is shutting down: announce it, finish what runs and return from {@link Session#run}. */
        boolean draining();

        /** Closes the socket, which ends a blocked read or write. */
        void close();

        /**
         * A complete request, under the rules HTTP/1.1 requests have to meet.
         *
         * @param target  {@code :path}
         * @param headers without pseudo-headers; {@code :authority} goes in as {@code host}
         * @throws IllegalArgumentException if it breaks a rule: reset the stream
         */
        Request request(String method, String target, Headers headers, byte[] body);

        /**
         * Runs the handler and writes its answer to {@code reply}. Blocks: give each request a virtual thread of its own.
         *
         * @throws IOException if the answer could not be sent completely: reset the stream
         */
        void respond(Request request, Reply reply) throws IOException;

        /** Counts a timeout and tells the {@link ServerListener}. */
        void timedOut(String phase);
    }

    /** Where one response goes. */
    interface Reply {
        /**
         * @param headers lower case, without {@code :status} and without connection-specific fields
         * @param length  bytes of body that will follow, or -1 if not known
         * @param last    there is no body: end the stream
         */
        void head(int status, Headers headers, long length, boolean last) throws IOException;

        /**
         * The body, asked for once and only if {@code last} was false. {@code flush()} must reach the client. {@code close()}
         * ends the stream; it is not called when the body could not be completed.
         */
        OutputStream body() throws IOException;
    }

    /** The limits of {@link ServerConfig} that concern a protocol. */
    record Limits(int maxConcurrentStreams, int maxHeaderBytes, int maxHeaderCount, int maxBodyBytes,
                  Duration headerTimeout, Duration bodyTimeout, Duration idleTimeout, Duration writeTimeout) { }
}
