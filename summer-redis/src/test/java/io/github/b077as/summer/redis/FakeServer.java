package io.github.b077as.summer.redis;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/** A server that answers as a test says, and byte by byte if it wants to. */
final class FakeServer implements AutoCloseable {
    static final String HELLO = "%3\r\n$6\r\nserver\r\n$5\r\nredis\r\n$7\r\nversion\r\n$6\r\n8.12.2\r\n$4\r\nrole\r\n$6\r\nmaster\r\n";

    interface Behaviour {
        /** What to do with a command. Null for the usual answer. */
        String answer(List<String> command, OutputStream out, Socket socket) throws Exception;
    }

    final List<List<String>> commands = new CopyOnWriteArrayList<>();
    final AtomicInteger connections = new AtomicInteger();
    final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private final ServerSocket server;
    private volatile Behaviour behaviour;

    FakeServer(Behaviour behaviour) throws IOException { this(behaviour, new ServerSocket(0, 50, InetAddress.getLoopbackAddress())); }

    FakeServer(Behaviour behaviour, ServerSocket server) {
        this.behaviour = behaviour;
        this.server = server;
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket socket = server.accept();
                    connections.incrementAndGet();
                    sockets.add(socket);
                    Thread.ofPlatform().daemon().start(() -> serve(socket));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    void behave(Behaviour other) { behaviour = other; }

    String url() { return "redis://127.0.0.1:" + server.getLocalPort(); }

    int port() { return server.getLocalPort(); }

    private void serve(Socket socket) {
        try (socket) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            while (true) {
                List<String> command = read(in);
                if (server.isClosed()) return;     // gone: what still arrives is not answered
                commands.add(command);
                String answer = behaviour.answer(command, out, socket);
                if (answer == null) {
                    answer = switch (command.getFirst()) {
                        case "HELLO" -> HELLO;
                        case "PING" -> "+PONG\r\n";
                        default -> "+OK\r\n";
                    };
                }
                out.write(answer.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception e) {
            // the test is over, or wanted it
        }
    }

    private static List<String> read(InputStream in) throws IOException {
        int n = Integer.parseInt(line(in).substring(1));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            byte[] text = in.readNBytes(Integer.parseInt(line(in).substring(1)));
            out.add(new String(text, StandardCharsets.UTF_8));
            in.readNBytes(2);
        }
        return out;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder out = new StringBuilder();
        for (int c = in.read(); c != '\r'; c = in.read()) {
            if (c < 0) throw new EOFException();
            out.append((char) c);
        }
        in.read();
        return out.toString();
    }

    void drop() throws IOException {
        for (Socket socket : sockets) socket.close();
    }

    @Override public void close() throws IOException {
        server.close();
        drop();
    }
}
