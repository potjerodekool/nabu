import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/** Sockets and the selector of the JDK on the natives of the runtime: an echo server that selects (accept, read, write), a client that
 * blocks, a read that times out, a thread that waits in accept and is woken by a close, and the wakeup of a selector. */
public class NetSelectorTest {
    public static void main(String[] args) throws Exception {
        echo();
        timeout();
        closeWhileAccepting();
        wakeup();
    }

    static void echo() throws Exception {
        Selector selector = Selector.open();
        ServerSocketChannel server = ServerSocketChannel.open();
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        server.configureBlocking(false);
        server.register(selector, SelectionKey.OP_ACCEPT);
        int port = ((InetSocketAddress) server.getLocalAddress()).getPort();
        Thread loop = new Thread(() -> {
            try {
                int closed = 0;
                while (closed < 3) {
                    selector.select();
                    Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                    while (it.hasNext()) {
                        SelectionKey key = it.next();
                        it.remove();
                        if (key.isAcceptable()) {
                            SocketChannel c = server.accept();
                            c.configureBlocking(false);
                            c.register(selector, SelectionKey.OP_READ, ByteBuffer.allocate(64));
                        } else if (key.isReadable()) {
                            SocketChannel c = (SocketChannel) key.channel();
                            ByteBuffer b = (ByteBuffer) key.attachment();
                            int n = c.read(b);
                            if (n < 0) { c.close(); closed++; continue; }
                            b.flip();
                            while (b.hasRemaining()) c.write(b);
                            b.clear();
                        }
                    }
                }
                server.close();
                selector.close();
            } catch (IOException e) {
                System.out.println("server " + e);
            }
        });
        loop.start();
        for (int i = 0; i < 3; i++) {
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setTcpNoDelay(true);
                OutputStream out = s.getOutputStream();
                out.write(("hello " + i).getBytes(StandardCharsets.UTF_8));
                out.flush();
                byte[] buf = new byte[16];
                int n = s.getInputStream().read(buf);
                System.out.println("echo " + new String(buf, 0, n, StandardCharsets.UTF_8) + " " + s.getInetAddress().getHostAddress() + " " + (s.getPort() == port));
            }
        }
        loop.join();
        System.out.println("echo done " + selector.isOpen());
    }

    static void timeout() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            try (Socket s = new Socket("127.0.0.1", server.getLocalPort())) {
                s.setSoTimeout(200);
                try { s.getInputStream().read(); System.out.println("timeout: no exception"); }
                catch (SocketTimeoutException e) { System.out.println("timeout " + e.getMessage()); }
            }
            server.setSoTimeout(100);
            server.accept().close();   // the connection of the client above waits in the backlog
            try { server.accept(); System.out.println("accept: no exception"); }
            catch (SocketTimeoutException e) { System.out.println("accept timeout"); }
        }
    }

    static void closeWhileAccepting() throws Exception {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            try { server.accept(); System.out.println("accepted?"); }
            catch (IOException e) { System.out.println("accept ended " + server.isClosed()); }
        });
        t.start();
        Thread.sleep(200);
        server.close();
        t.join();
    }

    static void wakeup() throws Exception {
        Selector selector = Selector.open();
        Thread t = new Thread(() -> { try { Thread.sleep(200); } catch (InterruptedException e) { } selector.wakeup(); });
        t.start();
        System.out.println("select " + selector.select() + " " + selector.isOpen());
        t.join();
        System.out.println("selectNow " + selector.selectNow());
        selector.close();
    }
}
