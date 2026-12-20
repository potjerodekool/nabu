import java.io.*;
import java.lang.invoke.*;
import java.net.*;
import java.util.*;

/* Parts of the JDK API the interpreter did not have (#74): the output is compared with the output of java. */
public class MissingPiecesTest {
    static String join(String... a) { return a.length + String.join("", a); }
    static class Copy implements Cloneable { public Object clone() throws CloneNotSupportedException { return super.clone(); } }

    public static void main(String[] args) throws Throwable {
        cloning();
        streams();
        handles();
        callSites();
        http();
        System.out.println(Integer.class.getField("TYPE").get(null));
        var buffered = new ByteArrayOutputStream();
        var closing = new PrintStream(buffered);
        closing.print("closed");
        closing.close();
        System.out.println(buffered + " " + closing.checkError() + " " + System.out.checkError());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { System.out.println("shutdown hook"); System.out.close(); }));
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> System.out.println("default handler " + e.getMessage()));
        Thread thread = new Thread(() -> { throw new RuntimeException("in a thread"); });
        thread.start();
        thread.join();
        throw new IllegalStateException("in main");
    }

    static void cloning() throws Exception {
        try { new MissingPiecesTest().clone(); System.out.println("cloned"); }
        catch (CloneNotSupportedException e) { System.out.println("not cloneable " + e.getMessage()); }
        System.out.println(new Copy().clone() != null);
    }

    static void streams() {
        var bytes = new ByteArrayOutputStream();
        var print = new PrintStream(bytes);
        print.print("a"); print.println(1); print.printf("%d;", 5); print.print('c'); print.println(2.5); print.write(65); print.flush();
        System.out.println("[" + bytes + "]");
        PrintStream out = System.out;
        var redirected = new ByteArrayOutputStream();
        System.setOut(new PrintStream(redirected, true));
        System.out.println("redirected");
        System.setOut(out);
        System.out.println("captured " + redirected.toString().trim());
    }

    static void handles() throws Throwable {
        var lookup = MethodHandles.lookup();
        var concat = lookup.findVirtual(String.class, "concat", MethodType.methodType(String.class, String.class));
        var varargs = lookup.findStatic(MissingPiecesTest.class, "join", MethodType.methodType(String.class, String[].class));
        System.out.println((String) varargs.invoke("x", "y"));
        System.out.println((List<?>) lookup.findStatic(List.class, "of", MethodType.methodType(List.class, Object[].class)).asVarargsCollector(Object[].class).invoke("x", "y"));
        System.out.println((String) MethodHandles.exactInvoker(concat.type()).invoke(concat, "i", "j"));
        System.out.println((String) MethodHandles.invoker(concat.type()).invoke(concat, "k", "l"));
        System.out.println(MethodHandles.dropReturn(concat).type().returnType());
    }

    static void callSites() throws Throwable {
        var one = MethodHandles.constant(String.class, "one");
        var two = MethodHandles.constant(String.class, "two");
        var site = new MutableCallSite(one);
        var invoker = site.dynamicInvoker();
        System.out.println((String) invoker.invoke());
        site.setTarget(two);
        System.out.println((String) invoker.invoke());
        var point = new SwitchPoint();
        var guarded = point.guardWithTest(one, two);
        System.out.println((String) guarded.invoke() + " " + point.hasBeenInvalidated());
        SwitchPoint.invalidateAll(new SwitchPoint[]{point});
        System.out.println((String) guarded.invoke() + " " + point.hasBeenInvalidated());
    }

    static void http() throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var serve = new Thread(() -> {
                try (var socket = server.accept()) {
                    var in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                    while (!in.readLine().isEmpty()) { }
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".getBytes());
                } catch (IOException e) {
                    System.out.println("server " + e);
                }
            });
            serve.start();
            var connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + server.getLocalPort() + "/").toURL().openConnection(Proxy.NO_PROXY);
            System.out.println(connection.getResponseCode() + " " + new String(connection.getInputStream().readAllBytes()));
            serve.join();
        }
    }
}
