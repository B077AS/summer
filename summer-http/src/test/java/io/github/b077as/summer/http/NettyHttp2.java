package io.github.b077as.summer.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.DefaultHttp2DataFrame;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame;
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2Error;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2FrameStream;
import io.netty.handler.codec.http2.Http2Headers;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.util.ReferenceCountUtil;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Netty's HTTP/2 codec behind {@link Protocol}: the proof that a library can take over from our own. It is enough for the
 * tests, not a product: no deadlines, no back pressure on responses and no drain.
 */
final class NettyHttp2 implements Protocol {
    @Override public Session serve(Host host) {
        return new Connection(host);
    }

    private static final class Pending {
        Http2Headers headers;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
    }

    /** The codec is single threaded, so the channel is only touched while holding this object's monitor. */
    private static final class Connection extends ChannelInboundHandlerAdapter implements Session {
        private final Host host;
        private final EmbeddedChannel channel;
        private final Map<Http2FrameStream, Pending> requests = new HashMap<>();

        Connection(Host host) {
            this.host = host;
            this.channel = new EmbeddedChannel(Http2FrameCodecBuilder.forServer().build(), this);
        }

        @Override public void run() throws IOException {
            synchronized (this) {
                send();
            }
            byte[] buffer = new byte[16 * 1024];
            for (int n = host.in().read(buffer); n >= 0; n = host.in().read(buffer)) {
                synchronized (this) {
                    channel.writeInbound(Unpooled.copiedBuffer(buffer, 0, n));
                    send();
                }
            }
        }

        @Override public void abort() {
            host.close();
        }

        @Override public void channelRead(ChannelHandlerContext ctx, Object message) {
            if (message instanceof Http2HeadersFrame headers) {
                Pending p = new Pending();
                p.headers = headers.headers();
                requests.put(headers.stream(), p);
                if (headers.isEndStream()) dispatch(headers.stream());
            } else if (message instanceof Http2DataFrame data) {
                Pending p = requests.get(data.stream());
                if (p != null) {
                    byte[] bytes = ByteBufUtil.getBytes(data.content());
                    p.body.write(bytes, 0, bytes.length);
                    if (p.body.size() > host.limits().maxBodyBytes()) {
                        requests.remove(data.stream());
                        ctx.write(new DefaultHttp2ResetFrame(Http2Error.CANCEL).stream(data.stream()));
                    } else if (data.initialFlowControlledBytes() > 0) {
                        ctx.write(new DefaultHttp2WindowUpdateFrame(data.initialFlowControlledBytes()).stream(data.stream()));
                    }
                    if (data.isEndStream() && requests.containsKey(data.stream())) dispatch(data.stream());
                }
                data.release();
            } else {
                ReferenceCountUtil.release(message);
            }
        }

        private void dispatch(Http2FrameStream stream) {
            Pending p = requests.remove(stream);
            Headers headers = new Headers();
            if (p.headers.authority() != null) headers.add("host", p.headers.authority().toString());
            for (Map.Entry<CharSequence, CharSequence> e : p.headers) {
                String name = e.getKey().toString();
                if (!name.startsWith(":")) headers.add(name, e.getValue().toString());
            }
            String method = String.valueOf(p.headers.method());
            String path = String.valueOf(p.headers.path());
            byte[] body = p.body.toByteArray();
            Thread.startVirtualThread(() -> {
                try {
                    host.respond(host.request(method, path, headers, body), new Answer(stream));
                } catch (IllegalArgumentException | IOException refused) {
                    write(new DefaultHttp2ResetFrame(Http2Error.PROTOCOL_ERROR).stream(stream));
                }
            });
        }

        private synchronized void write(Object frame) {
            channel.writeOutbound(frame);
            try {
                send();
            } catch (IOException gone) {
                host.close();
            }
        }

        private void send() throws IOException {
            channel.runPendingTasks();
            channel.flushOutbound();
            for (ByteBuf b = channel.readOutbound(); b != null; b = channel.readOutbound()) {
                byte[] bytes = ByteBufUtil.getBytes(b);
                b.release();
                if (bytes.length > 0) host.out().write(bytes);
            }
        }

        private final class Answer implements Reply {
            private final Http2FrameStream stream;

            Answer(Http2FrameStream stream) {
                this.stream = stream;
            }

            @Override public void head(int status, Headers headers, long length, boolean last) {
                Http2Headers h = new DefaultHttp2Headers().status(Integer.toString(status));
                for (int i = 0; i < headers.size(); i++) h.add(headers.nameAt(i), headers.valueAt(i));
                write(new DefaultHttp2HeadersFrame(h, last).stream(stream));
            }

            @Override public OutputStream body() {
                return new OutputStream() {
                    @Override public void write(int b) {
                        write(new byte[] {(byte) b}, 0, 1);
                    }

                    @Override public void write(byte[] b, int off, int len) {
                        Connection.this.write(new DefaultHttp2DataFrame(Unpooled.copiedBuffer(b, off, len), false).stream(stream));
                    }

                    @Override public void close() {
                        Connection.this.write(new DefaultHttp2DataFrame(Unpooled.EMPTY_BUFFER, true).stream(stream));
                    }
                };
            }
        }
    }
}
