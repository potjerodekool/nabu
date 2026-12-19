import java.io.*;
import java.util.Arrays;
import java.util.zip.*;

/** Compression with the Deflater: the bytes are those of java; what it makes reads back. */
public class DeflaterTest {
    static byte[] data() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) sb.append("item ").append(i % 37).append(';');
        return sb.toString().getBytes();
    }
    static String digest(byte[] b, int n) {
        CRC32 c = new CRC32(); c.update(b, 0, n);
        return n + " " + c.getValue();
    }
    public static void main(String[] args) throws Exception {
        byte[] data = data();
        for (int level : new int[] {Deflater.NO_COMPRESSION, Deflater.BEST_SPEED, Deflater.DEFAULT_COMPRESSION, Deflater.BEST_COMPRESSION}) {
            for (boolean nowrap : new boolean[] {false, true}) {
                Deflater d = new Deflater(level, nowrap);
                d.setInput(data);
                d.finish();
                byte[] out = new byte[data.length + 100];
                int n = 0;
                while (!d.finished()) n += d.deflate(out, n, Math.min(64, out.length - n));
                System.out.println(digest(out, n) + " " + d.getBytesRead() + " " + d.getBytesWritten() + " " + d.getAdler());
                d.end();
                Inflater inf = new Inflater(nowrap);
                inf.setInput(out, 0, n);
                byte[] back = new byte[data.length];
                int m = 0;
                while (!inf.finished() && m < back.length) m += inf.inflate(back, m, back.length - m);
                System.out.println(Arrays.equals(data, back) + " " + m);
            }
        }
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream o = new GZIPOutputStream(gz)) { o.write(data); }
        System.out.println(digest(gz.toByteArray(), gz.size()));
        System.out.println(Arrays.equals(data, new GZIPInputStream(new ByteArrayInputStream(gz.toByteArray())).readAllBytes()));
        ByteArrayOutputStream zip = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(zip)) {
            ZipEntry e = new ZipEntry("a.txt");
            e.setTime(0);
            z.putNextEntry(e);
            z.write(data);
            z.closeEntry();
        }
        ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip.toByteArray()));
        System.out.println(in.getNextEntry().getName() + " " + Arrays.equals(data, in.readAllBytes()));
        Deflater d = new Deflater();
        d.end();
        try { d.deflate(new byte[10]); } catch (NullPointerException | IllegalStateException e) { System.out.println("closed"); }
    }
}
