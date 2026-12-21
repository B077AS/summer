package io.github.b077as.summer.http;

import java.io.*;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A deliberately dumb HTTP/1.1 client over a raw socket, so tests control every byte (and every pause). */
final class Raw implements AutoCloseable {
    record Resp(int status, Map<String, String> headers, byte[] body) {
        String text() { return new String(body, StandardCharsets.UTF_8); }
        String header(String n) { return headers.get(n.toLowerCase()); }
    }

    final Socket socket;
    private final InputStream in;
    InputStream stream() { return in; }
    private final OutputStream out;

    Raw(int port) throws IOException { this(new Socket("127.0.0.1", port)); }

    /** A TLS client: handshake done, optional SNI name, optional protocol list. */
    static Raw tls(int port, javax.net.ssl.SSLContext ctx, String sni, String... protocols) throws IOException {
        javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) ctx.getSocketFactory().createSocket(java.net.InetAddress.getByName("127.0.0.1"), port);
        javax.net.ssl.SSLParameters p = s.getSSLParameters();
        if (sni != null) p.setServerNames(List.of(new javax.net.ssl.SNIHostName(sni)));
        if (protocols.length > 0) p.setProtocols(protocols);
        s.setSSLParameters(p);
        s.setSoTimeout(5000);
        s.startHandshake();
        return new Raw(s);
    }

    /** A TLS client that offers ALPN protocols (a client that does not offer any gets no negotiated protocol). */
    static Raw tlsAlpn(int port, javax.net.ssl.SSLContext ctx, String sni, String... alpn) throws IOException {
        javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket) ctx.getSocketFactory().createSocket(java.net.InetAddress.getByName("127.0.0.1"), port);
        javax.net.ssl.SSLParameters p = s.getSSLParameters();
        p.setServerNames(List.of(new javax.net.ssl.SNIHostName(sni)));
        p.setApplicationProtocols(alpn);
        s.setSSLParameters(p);
        s.setSoTimeout(5000);
        s.startHandshake();
        return new Raw(s);
    }

    Raw(Socket socket) throws IOException {
        this.socket = socket;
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
        Resp r = readHead();
        if (r == null) return null;
        int status = r.status();
        if (head || status == 204 || status == 304 || status == 100) return r;
        if ("chunked".equalsIgnoreCase(r.headers().get("transfer-encoding"))) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] chunk;
            while ((chunk = readChunk()) != null) all.write(chunk);
            return new Resp(status, r.headers(), all.toByteArray());
        }
        String cl = r.headers().get("content-length");
        if (cl == null) return new Resp(status, r.headers(), in.readAllBytes());           // close-delimited
        int len = Integer.parseInt(cl);
        byte[] body = in.readNBytes(len);
        if (body.length != len) throw new EOFException("short body: " + body.length + " of " + len);
        return new Resp(status, r.headers(), body);
    }

    /** Reads only the status line and headers (the body is left on the wire). */
    Resp readHead() throws IOException {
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
        return new Resp(status, h, new byte[0]);
    }

    /** Reads one chunk of a chunked body; null for the terminating zero chunk. */
    byte[] readChunk() throws IOException {
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != '\n') { if (c < 0) throw new EOFException("eof in chunk size"); if (c != '\r') line.append((char) c); }
        int size = Integer.parseInt(line.toString().trim(), 16);
        if (size == 0) { in.readNBytes(2); return null; }
        byte[] data = in.readNBytes(size);
        if (data.length != size) throw new EOFException("short chunk");
        in.readNBytes(2);
        return data;
    }

    /** True if the server closes the connection (EOF or reset) within the socket timeout. */
    boolean serverCloses() {
        try { return in.read() < 0; }
        catch (SocketTimeoutException e) { return false; }
        catch (IOException e) { return true; }
    }

    /** Discards whatever the server still sends and returns true once it closes the connection (false if it stays open past the socket timeout). */
    boolean drainsToClose() {
        try { while (in.read() >= 0) { /* discard */ } return true; }
        catch (SocketTimeoutException e) { return false; }
        catch (IOException e) { return true; }
    }

    @Override public void close() throws IOException { socket.close(); }

    static String get(String path) { return "GET " + path + " HTTP/1.1\r\nHost: t\r\n\r\n"; }
}
