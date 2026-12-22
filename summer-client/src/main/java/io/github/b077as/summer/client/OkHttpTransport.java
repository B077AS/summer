package io.github.b077as.summer.client;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.http.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.util.List;

/**
 * OkHttp as the client: {@code @Use(OkHttpTransport.class)}, or {@code Http.builder().transport(new OkHttpTransport())}.
 * Needs {@code com.squareup.okhttp3:okhttp-jvm} among the application's dependencies.
 */
@Component
public final class OkHttpTransport implements Transport.Factory {
    public OkHttpTransport() { }

    @Override
    public Transport create(Transport.Settings settings) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectTimeout(settings.connectTimeout())
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false);
        if (settings.tls() != null) builder.sslSocketFactory(settings.tls().getSocketFactory(), settings.trust());
        if (settings.version() == Version.HTTP_1_1) builder.protocols(List.of(Protocol.HTTP_1_1));
        OkHttpClient shared = builder.build();
        // "prior knowledge" is HTTP/2 without TLS, and OkHttp wants it asked for on its own
        OkHttpClient cleartextH2 = settings.version() == Version.HTTP_2
                ? shared.newBuilder().protocols(List.of(Protocol.H2_PRIOR_KNOWLEDGE)).build() : shared;
        return new Transport() {
            @Override
            public Received exchange(Sent sent) throws IOException {
                Request.Builder request = new Request.Builder().url(sent.uri().toString());
                for (int i = 0; i < sent.headers().size(); i++) request.addHeader(sent.headers().nameAt(i), sent.headers().valueAt(i));
                byte[] body = sent.body();
                boolean needsBody = switch (sent.method()) {
                    case "POST", "PUT", "PATCH" -> true;
                    default -> false;
                };
                if (body == null && needsBody) body = new byte[0];
                request.method(sent.method(), body == null ? null : RequestBody.create(body, null));
                OkHttpClient client = sent.uri().getScheme().equals("https") ? shared : cleartextH2;
                OkHttpClient timed = client.newBuilder().callTimeout(sent.timeout()).readTimeout(sent.timeout()).build();
                try (Response response = timed.newCall(request.build()).execute()) {
                    byte[] bytes = response.body().byteStream().readNBytes(sent.maxBytes());
                    if (bytes.length == sent.maxBytes() && response.body().byteStream().read() >= 0) {
                        throw new IOException("the response is larger than " + sent.maxBytes() + " bytes");
                    }
                    Headers headers = new Headers();
                    for (int i = 0; i < response.headers().size(); i++) headers.add(response.headers().name(i), response.headers().value(i));
                    Version version = response.protocol() == Protocol.HTTP_2 || response.protocol() == Protocol.H2_PRIOR_KNOWLEDGE
                            ? Version.HTTP_2 : Version.HTTP_1_1;
                    return new Received(response.code(), version, headers, bytes);
                }
            }

            @Override
            public void close() {
                shared.dispatcher().executorService().shutdown();
                shared.connectionPool().evictAll();
                cleartextH2.connectionPool().evictAll();
            }
        };
    }
}
