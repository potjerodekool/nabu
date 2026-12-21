import java.io.*;

/** available() of a pipe: the bytes of standard input that a program is piped (run with `echo hello pipe |`). */
public class PipeAvailableTest {
    public static void main(String[] args) throws Exception {
        Thread.sleep(300);
        InputStream in = new FileInputStream(FileDescriptor.in);
        System.out.println("available " + in.available());
        byte[] b = new byte[16];
        int n = in.read(b);
        System.out.println("read " + n + " " + new String(b, 0, n).trim());
    }
}
