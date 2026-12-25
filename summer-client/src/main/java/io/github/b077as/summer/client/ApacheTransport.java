package io.github.b077as.summer.client;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.http.Headers;
import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleRequestBuilder;
import org.apache.hc.client5.http.async.methods.SimpleRequestProducer;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.ProtocolVersion;
import org.apache.hc.core5.http.nio.support.AbstractAsyncResponseConsumer;
import org.apache.hc.core5.http.nio.entity.AbstractBinAsyncEntityConsumer;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.util.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Apache HttpClient 5 as the client: {@code @Use(ApacheTransport.class)}, or
 * {@code Http.builder().transport(new ApacheTransport())}. Needs {@code org.apache.httpcomponents.client5:httpclient5}
 * among the application's dependencies. It is the asynchronous client, as the classic one has no HTTP/2.
 */
@Component
public final class ApacheTransport implements Transport.Factory {
    public ApacheTransport() { }

    @Override
    public Transport create(Transport.Settings settings) {
        HttpVersionPolicy policy = switch (settings.version()) {
            case AUTO -> HttpVersionPolicy.NEGOTIATE;
            case HTTP_1_1 -> HttpVersionPolicy.FORCE_HTTP_1;
            case HTTP_2 -> HttpVersionPolicy.FORCE_HTTP_2;
        };
        PoolingAsyncClientConnectionManagerBuilder manager = PoolingAsyncClientConnectionManagerBuilder.create()
                // by default the sixth call to a host waits for one of five connections until its time is up
                .setMaxConnPerRoute(Integer.MAX_VALUE)
                .setMaxConnTotal(Integer.MAX_VALUE)
                .setDefaultTlsConfig(TlsConfig.custom().setVersionPolicy(policy).build())
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(settings.connectTimeout().toMillis())).build());
        if (settings.tls() != null) {
            manager.setTlsStrategy(ClientTlsStrategyBuilder.create().setSslContext(settings.tls()).buildAsync());
        }
        PoolingAsyncClientConnectionManager connections = manager.build();
        CloseableHttpAsyncClient client = HttpAsyncClients.custom()
                .setConnectionManager(connections)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableContentCompression()     // it would unpack the body and leave the headers saying otherwise
                .build();
        client.start();
        return new Transport() {
            @Override
            public Received exchange(Sent sent) throws IOException, InterruptedException {
                SimpleRequestBuilder request = SimpleRequestBuilder.create(sent.method()).setUri(sent.uri());
                ContentType type = ContentType.APPLICATION_OCTET_STREAM;
                for (int i = 0; i < sent.headers().size(); i++) {
                    String name = sent.headers().nameAt(i);
                    if (name.equals("content-type")) type = ContentType.parse(sent.headers().valueAt(i));
                    else request.addHeader(name, sent.headers().valueAt(i));
                }
                if (sent.body() != null) request.setBody(sent.body(), type);
                SimpleHttpRequest built = request.build();
                Future<Received> call = client.execute(SimpleRequestProducer.create(built), consumer(sent.maxBytes()), null);
                try {
                    return call.get(sent.timeout().toNanos(), TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    call.cancel(true);
                    throw new IOException("no complete response within " + sent.timeout());
                } catch (ExecutionException e) {
                    throw new IOException(String.valueOf(e.getCause().getMessage()), e.getCause());
                } catch (InterruptedException e) {
                    call.cancel(true);
                    throw e;
                }
            }

            @Override
            public void close() {
                client.close(CloseMode.IMMEDIATE);
            }
        };
    }

    private static AbstractAsyncResponseConsumer<Transport.Received, byte[]> consumer(int max) {
        AbstractBinAsyncEntityConsumer<byte[]> body = new AbstractBinAsyncEntityConsumer<>() {
            private final ByteArrayOutputStream received = new ByteArrayOutputStream();

            @Override protected void streamStart(ContentType contentType) { }

            @Override protected int capacityIncrement() { return 64 * 1024; }

            @Override protected void data(ByteBuffer src, boolean endOfStream) throws IOException {
                if (src.remaining() > max - received.size()) throw new IOException("the response is larger than " + max + " bytes");
                byte[] bytes = new byte[src.remaining()];
                src.get(bytes);
                received.writeBytes(bytes);
            }

            @Override protected byte[] generateContent() { return received.toByteArray(); }

            @Override public void releaseResources() { }
        };
        return new AbstractAsyncResponseConsumer<Transport.Received, byte[]>(body) {
            @Override protected Transport.Received buildResult(HttpResponse response, byte[] bytes, ContentType contentType) {
                Headers headers = new Headers();
                for (Header header : response.getHeaders()) headers.add(header.getName(), header.getValue());
                ProtocolVersion spoken = response.getVersion();
                Version version = spoken != null && spoken.getMajor() == 2 ? Version.HTTP_2 : Version.HTTP_1_1;
                return new Transport.Received(response.getCode(), version, headers, bytes == null ? new byte[0] : bytes);
            }

            @Override public void informationResponse(HttpResponse response, org.apache.hc.core5.http.protocol.HttpContext context) { }
        };
    }
}
