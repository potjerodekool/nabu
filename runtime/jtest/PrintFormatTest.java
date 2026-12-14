import java.io.*;
import java.util.*;

/** PrintWriter on System.out, printf/format of Formatter, PrintWriter and String.formatted. */
public class PrintFormatTest {
    public static void main(String[] args) throws Exception {
        PrintWriter w = new PrintWriter(System.out);
        w.printf("%d-%s-%5.2f%n", 7, "x", 2.5);
        w.format("%05d|%-4s|%x%n", 42, "ab", 255);
        w.println("plain " + 1);
        w.print('c');
        w.println();
        w.flush();
        StringWriter sw = new StringWriter();
        PrintWriter w2 = new PrintWriter(sw);
        w2.printf("%s=%d;", "a", 1).printf("%s=%d", "b", 2);
        w2.flush();
        System.out.println(sw);
        StringBuilder sb = new StringBuilder();
        Formatter f = new Formatter(sb);
        f.format("%3d|%s", 5, "z").format("|%b", true);
        System.out.println(sb + " " + f);
        System.out.println("%s and %s".formatted("one", 2));
        BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(System.out));
        bw.write("buffered");
        bw.newLine();
        bw.flush();
    }
}
