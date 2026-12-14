import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.*;

public class JdkApi2Test {
    interface Greeter { String greet(String n); default String hi() { return greet("hi"); } }
    static abstract class Animal { abstract String sound(); public String toString() { return getClass().getSimpleName() + ":" + sound(); } }
    static class Dog extends Animal { String sound() { return "woof"; } }
    static class Cat extends Animal { String sound() { return "meow"; } }
    static <T extends Comparable<T>> T max(List<T> l) { T m = l.get(0); for (T x : l) if (x.compareTo(m) > 0) m = x; return m; }
    static int fib(int n) { return n < 2 ? n : fib(n - 1) + fib(n - 2); }
    static String t(String n, Callable<Object> c) {
        try { return n + "=" + c.call(); } catch (Throwable e) { return n + "!" + e.getClass().getName() + ":" + e.getMessage(); }
    }
    public static void main(String[] a) throws Exception {
        List<String> out = new ArrayList<>();
        out.add(t("iface", () -> { Greeter g = n -> "hello " + n; return g.hi() + " " + g.greet("x"); }));
        out.add(t("poly", () -> List.of(new Dog(), new Cat()).toString() + " " + max(List.of(3, 7, 5)) + " " + max(List.of("b", "z", "a"))));
        out.add(t("fib", () -> fib(20)));
        out.add(t("exc-chain", () -> { try { try { throw new IOException("io"); } catch (IOException e) { throw new RuntimeException("wrap", e); } } catch (RuntimeException e) { return e.getMessage() + "<" + e.getCause().getMessage() + " " + e.getCause().getClass().getSimpleName(); } }));
        out.add(t("finally", () -> { StringBuilder sb = new StringBuilder(); try { sb.append("t"); throw new IllegalStateException("x"); } catch (IllegalStateException e) { sb.append("c"); } finally { sb.append("f"); } return sb; }));
        out.add(t("twr", () -> { StringBuilder sb = new StringBuilder(); class R implements AutoCloseable { String n; R(String n) { this.n = n; sb.append("o" + n); } public void close() { sb.append("c" + n); } } try (R r1 = new R("1"); R r2 = new R("2")) { sb.append("b"); } return sb; }));
        out.add(t("stringwriter", () -> { StringWriter sw = new StringWriter(); try (PrintWriter pw = new PrintWriter(sw)) { pw.printf("%d-%s%n", 5, "x"); pw.println(3.5); } return sw.toString().replace("\n", "|"); }));
        out.add(t("bytes", () -> { ByteArrayOutputStream bo = new ByteArrayOutputStream(); try (DataOutputStream d = new DataOutputStream(bo)) { d.writeInt(258); d.writeUTF("é"); d.writeDouble(1.5); } byte[] b = bo.toByteArray(); DataInputStream di = new DataInputStream(new ByteArrayInputStream(b)); return b.length + " " + di.readInt() + di.readUTF() + di.readDouble(); }));
        out.add(t("reader", () -> { BufferedReader r = new BufferedReader(new StringReader("l1\nl2\n\nl4")); return r.lines().collect(Collectors.toList()) + " " + new Scanner("12 abc 3.5").nextInt(); }));
        out.add(t("charsets", () -> "héllo €".getBytes(StandardCharsets.UTF_8).length + " " + "héllo".getBytes(StandardCharsets.ISO_8859_1).length + " " + new String(new byte[] {(byte) 0xc3, (byte) 0xa9}, StandardCharsets.UTF_8) + " " + "😀".length() + " " + "😀".codePointCount(0, 2) + " " + "😀".getBytes(StandardCharsets.UTF_16).length));
        out.add(t("atomic", () -> { AtomicInteger ai = new AtomicInteger(5); AtomicLong al = new AtomicLong(); ai.incrementAndGet(); ai.addAndGet(10); al.accumulateAndGet(7, Long::sum); return ai + " " + al.get() + " " + ai.compareAndSet(16, 1) + ai; }));
        out.add(t("chm", () -> { ConcurrentHashMap<String, Integer> m = new ConcurrentHashMap<>(); m.put("a", 1); m.computeIfAbsent("b", k -> 2); m.merge("a", 10, Integer::sum); return new TreeMap<>(m) + " " + m.getOrDefault("z", -1); }));
        out.add(t("executor", () -> { ExecutorService ex = Executors.newFixedThreadPool(3); List<Future<Integer>> fs = new ArrayList<>(); for (int i = 1; i <= 4; i++) { final int n = i; fs.add(ex.submit(() -> n * n)); } int s = 0; for (Future<Integer> f : fs) s += f.get(); ex.shutdown(); return s + " " + ex.awaitTermination(5, TimeUnit.SECONDS); }));
        out.add(t("cf", () -> CompletableFuture.supplyAsync(() -> 20).thenApply(x -> x + 1).thenCombine(CompletableFuture.completedFuture(2), (x, y) -> x * y).get()));
        out.add(t("threads", () -> { int[] c = {0}; Object lock = new Object(); Thread[] ts = new Thread[4]; for (int i = 0; i < 4; i++) { ts[i] = new Thread(() -> { for (int j = 0; j < 1000; j++) synchronized (lock) { c[0]++; } }); ts[i].start(); } for (Thread th : ts) th.join(); return c[0]; }));
        out.add(t("latch", () -> { CountDownLatch l = new CountDownLatch(2); new Thread(l::countDown).start(); new Thread(l::countDown).start(); return l.await(5, TimeUnit.SECONDS); }));
        out.add(t("threadlocal", () -> { ThreadLocal<Integer> tl = ThreadLocal.withInitial(() -> 7); tl.set(9); int[] r = new int[1]; Thread th = new Thread(() -> r[0] = tl.get()); th.start(); th.join(); return tl.get() + " " + r[0]; }));
        out.add(t("generic", () -> { Map<String, List<Integer>> m = new TreeMap<>(); for (int i = 0; i < 6; i++) m.computeIfAbsent(i % 2 == 0 ? "even" : "odd", k -> new ArrayList<>()).add(i); return m; }));
        out.add(t("iter", () -> { Iterator<Integer> it = new ArrayList<>(List.of(1, 2, 3, 4)).iterator(); int s = 0; while (it.hasNext()) { int v = it.next(); if (v % 2 == 0) it.remove(); else s += v; } return s; }));
        out.add(t("cme", () -> { List<Integer> l = new ArrayList<>(List.of(1, 2, 3)); for (Integer i : l) if (i == 2) l.remove(i); return l; }));
        out.add(t("string-switch", () -> { String s = "two"; switch (s) { case "one": return 1; case "two": return 2; default: return 0; } }));
        out.add(t("ternary-box", () -> { Integer x = null; boolean f = false; return f ? x : Integer.valueOf(3); }));
        out.add(t("intcache", () -> { Integer p = 127, q = 127, r = 1000, s = 1000; return (p == q) + " " + r.equals(s); }));
        out.add(t("long-math", () -> Long.MAX_VALUE / 3 + " " + (Long.MAX_VALUE + 1) + " " + Long.parseLong("-9000000000") * 2 + " " + (5L << 40) + " " + (-17 >> 2) + " " + (-17 >>> 28) + " " + (byte) 200 + " " + (short) 70000 + " " + (int) 3.99e10 + " " + (long) -2.5 + " " + (char) 65.7));
        out.add(t("doubles", () -> 1.0 / 0 + " " + -1.0 / 0 + " " + 0.0 / 0 + " " + Double.compare(0.0, -0.0) + " " + Double.MIN_VALUE + " " + Float.MAX_VALUE + " " + (double) 1.1f + " " + 100.0 + " " + 1e21 + " " + 123456789.0 + " " + 0.00001234));
        out.add(t("arrays", () -> { int[][] g = new int[3][4]; g[1][2] = 5; char[] cs = "hello".toCharArray(); Arrays.fill(cs, 1, 3, '*'); Object[] os = {1, "a", null}; return Arrays.deepToString(g) + " " + new String(cs) + " " + Arrays.toString(os) + " " + Arrays.equals(new int[] {1}, new int[] {1}) + " " + Arrays.asList(1, 2).contains(2) + " " + Arrays.copyOfRange(new int[] {1, 2, 3, 4}, 1, 3).length; }));
        out.add(t("parselong", () -> Long.parseLong("-9000000000") + " " + Long.parseLong("+42") + " " + Long.valueOf("123456789012")));
        out.add(t("parselong2", () -> Long.parseLong("12ab")));
        out.add(t("props", () -> System.getProperty("line.separator").length() + " " + System.getProperty("user.dir").isEmpty() + " " + (System.currentTimeMillis() > 0) + " " + (System.nanoTime() != 0) + " " + System.getenv("PATH").isEmpty() + " " + Runtime.getRuntime().availableProcessors() / 1000));
        for (String s : out) System.out.println(s);
    }
}
