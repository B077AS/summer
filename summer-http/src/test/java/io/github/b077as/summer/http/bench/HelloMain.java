package io.github.b077as.summer.http.bench;

import io.github.b077as.summer.http.HttpServer;
import io.github.b077as.summer.http.ServerConfig;

import java.util.concurrent.Executor;

/** Benchmark target: answers "Hello, World!" to everything. Usage: HelloMain port loops [virtual|inline] */
public final class HelloMain {
    public static void main(String[] a) throws Exception {
        int port = Integer.parseInt(a[0]);
        int loops = a.length > 1 && !a[1].equals("auto") ? Integer.parseInt(a[1]) : 0;   // 0 = the engine's automatic choice
        boolean inline = a.length > 2 && a[2].equals("inline");
        ServerConfig.Builder b = ServerConfig.builder().port(port);
        if (loops > 0) b.loops(loops);
        if (inline) b.executor((Executor) Runnable::run);
        byte[] body = "Hello, World!".getBytes();
        HttpServer s = HttpServer.start(b.build(), x -> x.response().contentType("text/plain").body(body));
        System.out.println("READY summer " + port + " loops=" + (loops > 0 ? loops : "auto") + (inline ? " inline" : "") + " uptimeMs="
                + (System.currentTimeMillis() - ProcessHandle.current().info().startInstant().map(java.time.Instant::toEpochMilli).orElse(System.currentTimeMillis())));
        Thread.currentThread().join();
    }
}
