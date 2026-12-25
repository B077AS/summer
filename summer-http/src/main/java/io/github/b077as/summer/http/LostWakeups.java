package io.github.b077as.summer.http;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.LockSupport;

/**
 * A workaround for the JDK on Windows (seen with 25.0.5). When one virtual thread waits to read a socket while another
 * waits to write it, the socket sits in two of the JDK's native pollers, and Windows can then fail to deliver the event to
 * one of them: the thread stays parked although the socket is ready, until a timeout closes the connection. Waking it is
 * enough, as it then asks again. So while a connection is writing, its two threads are woken every few milliseconds, and
 * the reader once more afterwards. A thread woken for nothing just parks again, which {@link LockSupport} always allows.
 * <p>
 * This is <a href="https://bugs.openjdk.org/browse/JDK-8334574">JDK-8334574</a>; JDK 28 works around it itself.
 * <p>
 * One instance per connection that reads and writes at once (HTTP/2, WebSocket). Idle connections are not touched, and
 * other systems do nothing here.
 */
final class LostWakeups {
    private static final boolean POSSIBLE = System.getProperty("os.name").startsWith("Windows");
    private static final long EVERY_NANOS = 10_000_000;
    private static final Set<LostWakeups> ACTIVE = ConcurrentHashMap.newKeySet();
    private static final Thread TICKER = POSSIBLE ? Thread.ofPlatform().daemon().name("summer-http-wakeups").start(LostWakeups::tick) : null;

    private volatile Thread reader;
    private volatile Thread writer;                    // only while a write is in progress

    /** Called by the thread that reads the connection, before it starts. */
    void readingThread() { reader = Thread.currentThread(); }

    /** {@code out.write} and {@code flush}; one call at a time for a connection. */
    void write(OutputStream out, byte[] bytes, int offset, int length) throws IOException {
        if (TICKER == null) {
            out.write(bytes, offset, length);
            out.flush();
            return;
        }
        writer = Thread.currentThread();
        if (ACTIVE.add(this)) LockSupport.unpark(TICKER);
        try {
            out.write(bytes, offset, length);
            out.flush();
        } finally {
            writer = null;
        }
    }

    private static void tick() {
        while (true) {
            try {
                if (ACTIVE.isEmpty()) LockSupport.park();
                LockSupport.parkNanos(EVERY_NANOS);
                for (LostWakeups connection : ACTIVE) {
                    Thread writing = connection.writer;
                    if (writing != null) {
                        LockSupport.unpark(writing);
                    } else {
                        ACTIVE.remove(connection);
                        if (connection.writer != null) ACTIVE.add(connection);     // a write began meanwhile
                    }
                    LockSupport.unpark(connection.reader);
                }
            } catch (Throwable e) {
                // out of memory, say: without this thread connections would hang, so it goes on
            }
        }
    }
}
