package bench;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** Netty alone, written by hand. Everything runs on the event loop, so there is no database here: a query would block it. */
public class BenchApp {
    public record Message(String message) {
    }

    public record User(long id, String name) {
    }

    public record Item(String name, int count, List<String> tags) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] HELLO = "Hello, World!".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        EventLoopGroup loops = new MultiThreadIoEventLoopGroup(Runtime.getRuntime().availableProcessors(), NioIoHandler.newFactory());
        new ServerBootstrap()
                .group(loops)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 4096)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel channel) {
                        channel.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(1 << 20), new Api());
                    }
                })
                .bind(8080)
                .sync()
                .channel()
                .closeFuture()
                .sync();
    }

    private static final class Api extends SimpleChannelInboundHandler<FullHttpRequest> {
        private static volatile String date = "";
        private static volatile long dateSecond;

        @Override
        protected void channelRead0(ChannelHandlerContext context, FullHttpRequest request) {
            String path = request.uri();
            if (path.equals("/")) {
                send(context, HttpResponseStatus.OK, "text/plain", HELLO);
            } else if (path.equals("/json")) {
                json(context, new Message("Hello, World!"));
            } else if (path.startsWith("/users/")) {
                long id = Long.parseLong(path.substring("/users/".length()));
                json(context, new User(id, "user " + id));
            } else if (path.equals("/echo")) {
                json(context, JSON.readValue(ByteBufUtil.getBytes(request.content()), Item.class));
            } else {
                send(context, HttpResponseStatus.NOT_FOUND, "text/plain", new byte[0]);
            }
        }

        private static void json(ChannelHandlerContext context, Object value) {
            send(context, HttpResponseStatus.OK, "application/json", JSON.writeValueAsBytes(value));
        }

        private static void send(ChannelHandlerContext context, HttpResponseStatus status, String type, byte[] body) {
            var response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, Unpooled.wrappedBuffer(body));
            response.headers()
                    .set(HttpHeaderNames.CONTENT_TYPE, type)
                    .setInt(HttpHeaderNames.CONTENT_LENGTH, body.length)
                    .set(HttpHeaderNames.DATE, date());
            context.write(response);
        }

        private static String date() {
            long second = System.currentTimeMillis() / 1000;
            if (second != dateSecond) {
                date = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC));
                dateSecond = second;
            }
            return date;
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext context) {
            context.flush();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext context, Throwable cause) {
            context.close();
        }
    }
}
