package io.github.b077as.summer.http;

import java.io.*;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** A deliberately dumb HTTP/1.1 client over a raw socket, so tests control every byte (and every pause). */
final class Raw implements AutoCloseable {
    record Resp(int status, Map<String, String> headers, byte[] body) {
        String text() { return new String(body, StandardCharsets.UTF_8); }
        String header(String n) { return headers.get(n.toLowerCase()); }
    }

    final Socket socket;
    private final InputStream in;
    private final OutputStream out;

    Raw(int port) throws IOException {
        socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(5000);
        socket.setTcpNoDelay(true);
        in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
        out = socket.getOutputStream();
    }

    Raw send(String s) throws IOException { return send(s.getBytes(StandardCharsets.ISO_8859_1)); }
    Raw send(byte[] b) throws IOException { out.write(b); out.flush(); return this; }

    /** Sends one byte at a time with a short pause: the worst case for any incremental parser. */
    Raw drip(String s, int pauseMillis) throws IOException, InterruptedException {
        for (byte b : s.getBytes(StandardCharsets.ISO_8859_1)) { out.write(b); out.flush(); if (pauseMillis > 0) Thread.sleep(pauseMillis); }
        return this;
    }

    Resp read() throws IOException { return read(false); }

    /** Reads one response; null on a clean EOF before the first byte. {@code head} = the request was HEAD (no body even with Content-Length). */
    Resp read(boolean head) throws IOException {
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        int state = 0, c;
        while (state < 4) {
            c = in.read();
            if (c < 0) { if (hb.size() == 0) return null; throw new EOFException("eof inside response head: " + hb); }
            hb.write(c);
            state = (c == '\r' && (state == 0 || state == 2)) ? state + 1 : (c == '\n' && (state == 1 || state == 3)) ? state + 1 : 0;
        }
        String[] lines = hb.toString(StandardCharsets.ISO_8859_1).split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        Map<String, String> h = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int k = lines[i].indexOf(':');
            if (k > 0) h.put(lines[i].substring(0, k).toLowerCase(), lines[i].substring(k + 1).trim());
        }
        int len = (head || status == 204 || status == 304 || status == 100) ? 0 : Integer.parseInt(h.getOrDefault("content-length", "0"));
        byte[] body = in.readNBytes(len);
        if (body.length != len) throw new EOFException("short body: " + body.length + " of " + len);
        return new Resp(status, h, body);
    }

    /** True if the server closes the connection (EOF or reset) within the socket timeout. */
    boolean serverCloses() {
        try { return in.read() < 0; }
        catch (SocketTimeoutException e) { return false; }
        catch (IOException e) { return true; }
    }

    @Override public void close() throws IOException { socket.close(); }

    static String get(String path) { return "GET " + path + " HTTP/1.1\r\nHost: t\r\n\r\n"; }
}
