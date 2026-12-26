import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/** Opens many connections, sends one request on each and leaves them open. */
void main(String[] args) throws Exception {
    int wanted = Integer.parseInt(args[0]);
    int seconds = Integer.parseInt(args[1]);
    byte[] request = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes();
    byte[] answer = new byte[4096];
    List<Socket> open = new ArrayList<>();
    while (open.size() < wanted) {
        Socket socket = new Socket();
        socket.setSoTimeout(5000);
        socket.connect(new InetSocketAddress("127.0.0.1", 8080), 5000);
        socket.getOutputStream().write(request);
        InputStream in = socket.getInputStream();
        String text = "";
        while (!text.contains("Hello, World!")) {
            int n = in.read(answer);
            if (n < 0) {
                throw new IllegalStateException("closed after " + open.size() + " connections");
            }
            text += new String(answer, 0, n);
        }
        open.add(socket);
    }
    IO.println("open " + open.size());
    Thread.sleep(seconds * 1000L);
    int alive = 0;
    for (Socket socket : open) {
        socket.setSoTimeout(1);
        try {
            if (socket.getInputStream().read() >= 0) {
                alive++;
            }
        } catch (java.net.SocketTimeoutException silent) {
            alive++;
        }
    }
    IO.println("alive " + alive);
    System.exit(0);
}
