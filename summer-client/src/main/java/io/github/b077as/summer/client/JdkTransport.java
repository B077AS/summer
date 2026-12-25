package io.github.b077as.summer.client;

import io.github.b077as.summer.http.Headers;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** The default: the JDK's own client, no dependencies. */
final class JdkTransport implements Transport {
    private final HttpClient client;

    JdkTransport(Settings settings) {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(settings.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(settings.version() == Version.HTTP_1_1 ? HttpClient.Version.HTTP_1_1 : HttpClient.Version.HTTP_2);
        if (settings.tls() != null) builder.sslContext(settings.tls());
        client = builder.build();
    }

    @Override
    public Received exchange(Sent sent) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(sent.uri()).method(sent.method(),
                sent.body() == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(sent.body()));
        for (int i = 0; i < sent.headers().size(); i++) {
            String name = sent.headers().nameAt(i);
            String value = sent.headers().valueAt(i);
            // the JDK would send a "?" for each other character
            if (value.chars().anyMatch(c -> c > 0x7e)) throw new IllegalArgumentException("the JDK's client sends ASCII headers only: " + name);
            request.header(name, value);
        }
        // HttpRequest.timeout stops counting once the response headers arrive, so the deadline is kept here instead
        CompletableFuture<HttpResponse<byte[]>> call = client.sendAsync(request.build(), info -> new Limited(sent.maxBytes()));
        HttpResponse<byte[]> response;
        try {
            response = call.get(sent.timeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new IOException("no complete response within " + sent.timeout());
        } catch (ExecutionException e) {
            throw new IOException(String.valueOf(e.getCause().getMessage()), e.getCause());
        } catch (InterruptedException e) {
            call.cancel(true);
            throw e;
        }
        Headers headers = new Headers();
        response.headers().map().forEach((name, values) -> {
            if (!name.startsWith(":")) values.forEach(value -> headers.add(name, value));
        });
        Version version = response.version() == HttpClient.Version.HTTP_2 ? Version.HTTP_2 : Version.HTTP_1_1;
        return new Received(response.statusCode(), version, headers, response.body());
    }

    @Override
    public void close() {
        client.shutdownNow();
    }

    private static final class Limited implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private final int max;
        private Flow.Subscription subscription;

        Limited(int max) {
            this.max = max;
        }

        @Override public CompletionStage<byte[]> getBody() { return body; }

        @Override public void onSubscribe(Flow.Subscription s) {
            subscription = s;
            s.request(Long.MAX_VALUE);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > max - received.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IOException("the response is larger than " + max + " bytes"));
                    return;
                }
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                received.writeBytes(bytes);
            }
        }

        @Override public void onError(Throwable t) { body.completeExceptionally(t); }

        @Override public void onComplete() { body.complete(received.toByteArray()); }
    }
}
