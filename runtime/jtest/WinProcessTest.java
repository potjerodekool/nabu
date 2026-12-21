import java.io.*;
import java.util.concurrent.TimeUnit;

/** Processes on Windows (ProcessBuilder over CreateProcess with pipes); run by run-interp-win-vthreads.sh only. */
public class WinProcessTest {
    static String read(InputStream in) throws IOException { return new String(in.readAllBytes()).replace("\r\n", "\n").trim(); }

    public static void main(String[] args) throws Exception {
        Process p = new ProcessBuilder("cmd", "/c", "echo hello").start();
        System.out.println("echo [" + read(p.getInputStream()) + "] exit " + p.waitFor());

        p = new ProcessBuilder("cmd", "/c", "exit 7").start();
        System.out.println("exit " + p.waitFor());

        p = new ProcessBuilder("findstr", "x").start();
        try (OutputStream o = p.getOutputStream()) { o.write("ax\nb\ncx\n".getBytes()); }
        System.out.println("findstr [" + read(p.getInputStream()).replace("\n", "|") + "] exit " + p.waitFor());

        ProcessBuilder pb = new ProcessBuilder("cmd", "/c", "echo %NABU_T%");
        pb.environment().put("NABU_T", "v1");
        System.out.println("env [" + read(pb.start().getInputStream()) + "]");

        pb = new ProcessBuilder("cmd", "/c", "echo err 1>&2").redirectErrorStream(true);
        System.out.println("merged [" + read(pb.start().getInputStream()) + "]");

        p = new ProcessBuilder("cmd", "/c", "echo oops 1>&2").start();
        System.out.println("stderr [" + read(p.getErrorStream()) + "]");

        p = new ProcessBuilder("ping", "-n", "6", "127.0.0.1").start();
        System.out.println("timeout " + p.waitFor(200, TimeUnit.MILLISECONDS) + " alive " + p.isAlive() + " pid " + (p.pid() > 0));
        p.destroy();
        p.waitFor();
        System.out.println("destroyed alive " + p.isAlive());

        File out = File.createTempFile("nabu-proc", ".txt");
        for (int i = 1; i <= 2; i++) {
            Process q = new ProcessBuilder("cmd", "/c", "echo line" + i).redirectOutput(ProcessBuilder.Redirect.appendTo(out)).start();
            q.waitFor();
        }
        System.out.println("append [" + new String(java.nio.file.Files.readAllBytes(out.toPath())).replace("\r\n", "|") + "]");
        Process r = new ProcessBuilder("cmd", "/c", "echo over").redirectOutput(out).start();
        r.waitFor();
        System.out.println("overwrite [" + new String(java.nio.file.Files.readAllBytes(out.toPath())).replace("\r\n", "|") + "]");
        out.delete();

        Process c = new ProcessBuilder("ping", "-n", "6", "127.0.0.1").start();
        System.out.println("parent " + (c.toHandle().parent().map(ProcessHandle::pid).orElse(-1L) == ProcessHandle.current().pid()));
        System.out.println("children " + ProcessHandle.current().children().anyMatch(ph -> ph.pid() == c.pid()));
        System.out.println("descendants " + ProcessHandle.current().descendants().anyMatch(ph -> ph.pid() == c.pid()));
        c.destroy();
        c.waitFor();
        System.out.println("current pid " + (ProcessHandle.current().pid() > 0));
        try { new ProcessBuilder("nabu_no_such_program_xyz").start(); } catch (IOException e) { System.out.println(e.getMessage()); }
    }
}
