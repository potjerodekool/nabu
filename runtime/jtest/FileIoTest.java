import java.io.*;
import java.util.*;
public class FileIoTest {
    public static void main(String[] a) throws Exception {
        File f = File.createTempFile("nabu", ".txt");
        try (FileWriter w = new FileWriter(f)) { w.write("a\nb\nçé\n"); }
        System.out.println(f.exists() + " " + f.length() + " " + f.isFile() + " " + f.getName().endsWith(".txt") + " " + f.isDirectory() + " " + f.canRead());
        try (BufferedReader r = new BufferedReader(new FileReader(f))) { System.out.println(r.readLine() + r.readLine() + r.readLine() + r.readLine()); }
        try (FileInputStream in = new FileInputStream(f)) { System.out.println(in.readAllBytes().length + " " + in.available()); }
        try (FileOutputStream o = new FileOutputStream(f, true)) { o.write("zz".getBytes()); }
        System.out.println(f.length());
        try (Scanner sc = new Scanner(f)) { int n = 0; while (sc.hasNextLine()) { sc.nextLine(); n++; } System.out.println(n); }
        try (PrintWriter pw = new PrintWriter(f)) { pw.println("pw"); pw.printf("%d%n", 5); }
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) { raf.seek(raf.length()); raf.writeInt(7); raf.seek(0); System.out.println(raf.readLine() + " " + raf.length() + " " + raf.getFilePointer()); }
        File g = new File(f.getParentFile(), f.getName() + ".bak"); System.out.println(f.renameTo(g) + " " + f.exists() + " " + g.exists() + " " + g.delete() + " " + g.exists());
        File d = new File(f.getParentFile(), "nabu_dir_t"); System.out.println(d.mkdir() + " " + d.isDirectory());
        new File(d, "b.txt").createNewFile(); new File(d, "a.txt").createNewFile(); String[] names = d.list(); Arrays.sort(names); System.out.println(Arrays.toString(names) + " " + d.listFiles().length);   // the order of a directory is the file system's
        for (File c : d.listFiles()) c.delete(); System.out.println(d.delete() + " " + d.exists());
        try { new FileInputStream("/nonexistent/x"); } catch (FileNotFoundException e) { System.out.println(e.getMessage().startsWith("/nonexistent/x") || e.getMessage().startsWith("\\nonexistent\\x")); }
        System.out.println(new File("a/../b/./c").getCanonicalPath().replace('\\', '/').endsWith("/b/c") + " " + new File("x").getAbsoluteFile().isAbsolute());
        System.out.println(f.exists());
    }
}
