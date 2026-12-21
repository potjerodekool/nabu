import java.io.*;
import java.util.*;

/** System.in: standard input (the test pipes three lines in), read by a BufferedReader and by a Scanner, and System.setIn. */
public class SystemInTest {
    public static void main(String[] args) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(System.in));
        System.out.println("line1 " + r.readLine());
        Scanner sc = new Scanner(r);
        System.out.println("int " + sc.nextInt());
        System.out.println("rest " + sc.nextLine().trim() + "|" + (sc.hasNextLine() ? "more" : "none"));
        InputStream old = System.in;
        System.setIn(new ByteArrayInputStream("swapped".getBytes()));
        System.out.println("setIn " + new String(System.in.readAllBytes()));
        System.setIn(old);
        System.out.println("same " + (System.in == old));
    }
}
