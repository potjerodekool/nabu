import java.io.*;
import java.util.*;
import java.util.concurrent.*;
public class ProcessTest {
    static String read(InputStream in) throws IOException { return new String(in.readAllBytes()); }
    public static void main(String[] args) throws Exception {
        Process p = new ProcessBuilder("echo", "hi there").start();
        System.out.println("[" + read(p.getInputStream()).trim() + "]" + p.waitFor() + " " + p.isAlive() + p.exitValue() + (p.pid() > 0));
        p = new ProcessBuilder("sh", "-c", "echo out; echo err >&2; exit 3").start();
        System.out.println(read(p.getInputStream()).trim() + "|" + read(p.getErrorStream()).trim() + "|" + p.waitFor());
        p = new ProcessBuilder("cat").start();
        try (var w = new OutputStreamWriter(p.getOutputStream())) { w.write("piped\n"); }
        System.out.println(new BufferedReader(new InputStreamReader(p.getInputStream())).readLine() + p.waitFor());
        ProcessBuilder b = new ProcessBuilder("sh", "-c", "echo $FOO; pwd; echo e >&2"); b.environment().put("FOO", "bar"); b.directory(new File("/")); b.redirectErrorStream(true);
        System.out.println(read(b.start().getInputStream()).replace('\n', ' '));
        p = new ProcessBuilder("sleep", "30").start();
        System.out.println(p.isAlive() + " " + p.waitFor(100, TimeUnit.MILLISECONDS)); p.destroy(); System.out.println(p.waitFor() + " " + p.isAlive());
        try { new ProcessBuilder("/no/such/program").start(); } catch (IOException e) { System.out.println("IOException " + e.getMessage().startsWith("Cannot run program \"/no/such/program\"")); }
        p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "exit 7"}); System.out.println(p.waitFor());
        System.out.println(new ProcessBuilder("true").inheritIO().start().waitFor() + " " + p.onExit().get().exitValue());
    }
}
