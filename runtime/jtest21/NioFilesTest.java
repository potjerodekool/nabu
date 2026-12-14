import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

public class NioFilesTest {
    public static void main(String[] a) throws Exception {
        Path p = Paths.get("a", "b", "c.txt");
        System.out.println(p.getFileName() + " " + p.getParent() + " " + p.getNameCount() + " " + p.getName(1) + " " + p.isAbsolute());
        System.out.println(Path.of("x/./y/../z").normalize() + " " + Path.of("/a/b").relativize(Path.of("/a/c/d")) + " " + Path.of("/a/b").resolve("c").toString().replace('\\', '/') + " " + Path.of("a/b").resolveSibling("z"));
        Path dir = Files.createTempDirectory("nabuTest");
        Path f = dir.resolve("one.txt");
        Files.writeString(f, "alpha\nbeta\n");
        System.out.println(Files.exists(f) + " " + Files.size(f) + " " + Files.isRegularFile(f) + " " + Files.isDirectory(dir) + " " + Files.notExists(dir.resolve("none")));
        System.out.println(Files.readString(f).length() + " " + Files.readAllLines(f) + " " + Files.readAllBytes(f).length);
        Files.write(f, List.of("x", "y"), StandardOpenOption.APPEND);
        System.out.println(Files.readAllLines(f));
        Files.write(f, "bytes".getBytes());
        try (Stream<String> s = Files.lines(f)) { System.out.println(s.collect(Collectors.toList())); }
        Path g = dir.resolve("two.txt");
        Files.copy(f, g);
        try { Files.copy(f, g); } catch (FileAlreadyExistsException e) { System.out.println("exists " + e.getMessage().equals(g.toString())); }
        Files.copy(f, g, StandardCopyOption.REPLACE_EXISTING);
        Path h = dir.resolve("three.txt");
        Files.move(g, h);
        System.out.println(Files.exists(g) + " " + Files.exists(h));
        Files.createDirectories(dir.resolve("s/t"));
        Files.createFile(dir.resolve("s/t/z.txt"));
        try (Stream<Path> s = Files.list(dir)) { System.out.println(s.map(x -> x.getFileName().toString()).sorted().collect(Collectors.toList())); }
        try (Stream<Path> s = Files.walk(dir)) { System.out.println(s.count()); }
        try (BufferedWriter w = Files.newBufferedWriter(dir.resolve("w.txt"))) { w.write("line1"); w.newLine(); w.write("line2"); }
        try (BufferedReader r = Files.newBufferedReader(dir.resolve("w.txt"))) { System.out.println(r.readLine() + "|" + r.readLine() + "|" + r.readLine()); }
        try (OutputStream o = Files.newOutputStream(dir.resolve("w.txt"), StandardOpenOption.APPEND)) { o.write('!'); }
        try (InputStream in = Files.newInputStream(dir.resolve("w.txt"))) { System.out.println(in.readAllBytes().length); }
        try { Files.readString(dir.resolve("missing")); } catch (NoSuchFileException e) { System.out.println("nosuch " + e.getMessage().endsWith("missing")); }
        try { Files.delete(dir); } catch (DirectoryNotEmptyException e) { System.out.println("notempty"); }
        System.out.println(f.toFile().exists() + " " + new File(f.toString()).toPath().equals(f));
        try (Stream<Path> s = Files.walk(dir)) { s.sorted(Comparator.reverseOrder()).forEach(x -> x.toFile().delete()); }
        System.out.println(Files.exists(dir) + " " + Files.deleteIfExists(dir));
    }
}
