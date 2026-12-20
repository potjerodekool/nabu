import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.*;
import java.util.zip.*;

public class ApiConcurrencyTest {
    interface C { Object run() throws Exception; }
    static void t(String n, C c) {
        try { System.out.println(n + " = " + c.run()); }
        catch (Throwable e) { System.out.println(n + " ! " + e.getClass().getName() + ": " + e.getMessage()); }
    }
    public static void main(String[] args) {
        t("cf", () -> CompletableFuture.supplyAsync(() -> 3).thenApply(x -> x*2).thenCombine(CompletableFuture.supplyAsync(() -> "a"), (x,s) -> s+x).thenCompose(s -> CompletableFuture.completedFuture(s+"!")).get(5, TimeUnit.SECONDS));
        t("cfex", () -> CompletableFuture.supplyAsync(() -> { throw new IllegalStateException("boom"); }).exceptionally(e -> e.getClass().getSimpleName() + e.getMessage()).join());
        t("cfjoin", () -> CompletableFuture.failedFuture(new ArithmeticException("m")).join());
        t("cfget", () -> CompletableFuture.failedFuture(new ArithmeticException("m")).get());
        t("cfall", () -> { var a = CompletableFuture.runAsync(() -> {}); var b = CompletableFuture.supplyAsync(() -> 1); CompletableFuture.allOf(a,b).join(); return CompletableFuture.anyOf(b).join() + " " + a.isDone(); });
        t("latch", () -> { CountDownLatch l = new CountDownLatch(4); AtomicInteger n = new AtomicInteger(); for (int i = 0; i < 4; i++) new Thread(() -> { n.incrementAndGet(); l.countDown(); }).start(); return l.await(5, TimeUnit.SECONDS) + " " + n.get(); });
        t("sem", () -> { Semaphore s = new Semaphore(2); s.acquire(); boolean a = s.tryAcquire(), b = s.tryAcquire(); s.release(2); return "" + a + b + s.availablePermits(); });
        t("rw", () -> { ReentrantReadWriteLock l = new ReentrantReadWriteLock(); l.readLock().lock(); l.readLock().lock(); int r = l.getReadLockCount(); l.readLock().unlock(); l.readLock().unlock(); l.writeLock().lock(); boolean h = l.isWriteLockedByCurrentThread(); l.writeLock().unlock(); return r + " " + h; });
        t("stamped", () -> { StampedLock l = new StampedLock(); long s = l.tryOptimisticRead(); boolean v = l.validate(s); long w = l.writeLock(); boolean v2 = l.validate(s); l.unlockWrite(w); return "" + v + v2; });
        t("cond", () -> { ReentrantLock l = new ReentrantLock(); Condition c = l.newCondition(); l.lock(); try { return c.await(10, TimeUnit.MILLISECONDS) + " " + l.getHoldCount(); } finally { l.unlock(); } });
        t("illmon", () -> { new ReentrantLock().unlock(); return 0; });
        t("illmon2", () -> { new Object().notify(); return 0; });
        t("atomics", () -> { AtomicLong a = new AtomicLong(5); a.accumulateAndGet(3, Long::sum); LongAdder ad = new LongAdder(); java.util.stream.IntStream.range(0, 1000).parallel().forEach(i -> ad.add(i)); AtomicReference<String> r = new AtomicReference<>("a"); r.updateAndGet(s -> s+"b"); AtomicIntegerArray ar = new AtomicIntegerArray(3); ar.addAndGet(1, 4); LongAccumulator acc = new LongAccumulator(Math::max, 0); acc.accumulate(7); return a.get() + " " + ad.sum() + r.get() + ar + acc.get() + new AtomicBoolean().compareAndSet(false,true); });
        t("chm", () -> { ConcurrentHashMap<String,Integer> m = new ConcurrentHashMap<>(); m.put("a",1); m.merge("a",1,Integer::sum); m.compute("b",(k,v)->v==null?7:v); return m + " " + m.reduceValues(1, Integer::sum) + m.keySet(); });
        t("chmnull", () -> new ConcurrentHashMap<String,String>().put("a", null));
        t("queues", () -> { LinkedBlockingQueue<Integer> q = new LinkedBlockingQueue<>(1); boolean a = q.offer(1), b = q.offer(2); ArrayBlockingQueue<Integer> aq = new ArrayBlockingQueue<>(2); Thread p = new Thread(() -> { try { for (int i = 0; i < 5; i++) aq.put(i); } catch (InterruptedException e) {} }); p.start(); int s = 0; for (int i = 0; i < 5; i++) s += aq.take(); SynchronousQueue<String> sq = new SynchronousQueue<>(); new Thread(() -> { try { sq.put("hi"); } catch (InterruptedException e) {} }).start(); return "" + a + b + s + sq.take() + q.poll(1, TimeUnit.MILLISECONDS) + new ConcurrentLinkedQueue<>(List.of(1)) + new CopyOnWriteArrayList<>(List.of(2)) + new ConcurrentSkipListMap<>(Map.of(2,3,1,4)) + new PriorityBlockingQueue<>(List.of(3,1)).take(); });
        t("sched", () -> { var s = Executors.newScheduledThreadPool(2); try { var f = s.schedule(() -> "later", 20, TimeUnit.MILLISECONDS); CountDownLatch l = new CountDownLatch(3); var p = s.scheduleAtFixedRate(l::countDown, 0, 5, TimeUnit.MILLISECONDS); boolean ok = l.await(5, TimeUnit.SECONDS); p.cancel(false); return f.get() + ok + p.isCancelled(); } finally { s.shutdown(); } });
        t("pool", () -> { var e = Executors.newFixedThreadPool(3); List<Callable<Integer>> cs = new ArrayList<>(); for (int i = 0; i < 10; i++) { int k = i; cs.add(() -> k*k); } int s = 0; for (var f : e.invokeAll(cs)) s += f.get(); Object any = e.invokeAny(List.of(() -> "x")); e.shutdown(); boolean done = e.awaitTermination(5, TimeUnit.SECONDS); try { e.submit(() -> 1); } catch (RejectedExecutionException r) { return s + " " + any + done + e.isTerminated() + " rejected"; } return "accepted"; });
        t("phaser", () -> { Phaser p = new Phaser(1); for (int i = 0; i < 3; i++) { p.register(); new Thread(() -> p.arriveAndDeregister()).start(); } p.arriveAndAwaitAdvance(); return p.getRegisteredParties() + " " + p.getPhase(); });
        t("exch", () -> { Exchanger<String> x = new Exchanger<>(); new Thread(() -> { try { x.exchange("B"); } catch (InterruptedException e) {} }).start(); return x.exchange("A"); });
        t("tl", () -> { ThreadLocal<Integer> l = ThreadLocal.withInitial(() -> 1); InheritableThreadLocal<String> in = new InheritableThreadLocal<>(); in.set("p"); l.set(5); String[] r = new String[1]; Thread th = new Thread(() -> r[0] = l.get() + in.get()); th.start(); th.join(); return r[0] + l.get(); });
        t("interrupt", () -> { String[] r = new String[1]; Thread th = new Thread(() -> { try { Thread.sleep(10000); r[0] = "slept"; } catch (InterruptedException e) { r[0] = e.getMessage() + Thread.currentThread().isInterrupted(); } }); th.start(); th.interrupt(); th.join(); return r[0] + th.getState() + th.isAlive(); });
        t("barrier", () -> { CyclicBarrier b = new CyclicBarrier(3); AtomicInteger n = new AtomicInteger(); Thread[] ts = new Thread[3]; for (int i = 0; i < 3; i++) { ts[i] = new Thread(() -> { try { b.await(); n.incrementAndGet(); } catch (Exception e) {} }); ts[i].start(); } for (Thread x : ts) x.join(); return n.get(); });
        t("virt", () -> { try (var e = Executors.newVirtualThreadPerTaskExecutor()) { var f = e.submit(() -> Thread.currentThread().isVirtual()); return f.get() + " " + Thread.ofVirtual().name("v").unstarted(() -> {}).getName(); } });
        t("sync", () -> { Object lock = new Object(); int[] n = {0}; Thread[] ts = new Thread[4]; for (int i = 0; i < 4; i++) { ts[i] = new Thread(() -> { for (int j = 0; j < 1000; j++) synchronized (lock) { n[0]++; } }); ts[i].start(); } for (Thread x : ts) x.join(); return n[0]; });
        t("scoped", () -> { ScopedValue<String> v = ScopedValue.newInstance(); return ScopedValue.where(v, "sv").call(() -> v.get() + v.isBound()) + v.isBound(); });
        t("timer", () -> { Timer tm = new Timer(true); CountDownLatch l = new CountDownLatch(1); tm.schedule(new TimerTask() { public void run() { l.countDown(); } }, 5); boolean b = l.await(5, TimeUnit.SECONDS); tm.cancel(); return b; });
        t("uuid", () -> UUID.fromString("123e4567-e89b-12d3-a456-426614174000").version() + " " + UUID.nameUUIDFromBytes("x".getBytes()) + " " + UUID.randomUUID().toString().length());
        t("b64", () -> Base64.getEncoder().encodeToString("hello world".getBytes()) + " " + new String(Base64.getUrlDecoder().decode("aGk")) + Base64.getMimeEncoder().encodeToString(new byte[100]).length() + HexFormat.of().formatHex(new byte[]{1,-1}) + Arrays.toString(HexFormat.of().parseHex("0aff")));
        t("crc", () -> { CRC32 c = new CRC32(); c.update("abc".getBytes()); Adler32 a = new Adler32(); a.update("abc".getBytes()); CRC32C cc = new CRC32C(); cc.update("abc".getBytes()); return c.getValue() + " " + a.getValue() + " " + cc.getValue(); });
        t("random", () -> { Random r = new Random(1); SplittableRandom s = new SplittableRandom(1); return r.nextInt() + " " + r.nextInt(10) + " " + r.nextDouble() + " " + r.nextGaussian() + " " + r.nextBoolean() + " " + r.nextLong() + " " + s.nextInt(100) + " " + r.ints(3, 0, 9).boxed().toList() + " " + r.nextInt(5, 9); });
        t("randomgen", () -> java.util.random.RandomGenerator.of("L64X128MixRandom").getClass().getSimpleName());
        t("props", () -> { Properties p = new Properties(); p.load(new StringReader("a=1\nb : two\\\n three\n# c\nx=\\t!")); StringWriter w = new StringWriter(); p.store(w, null); String s = w.toString(); return new TreeMap<>(p) + " " + s.substring(s.indexOf('\n')+1).lines().sorted().toList(); });
        t("tok", () -> { StringTokenizer s = new StringTokenizer("a b,c", " ,", true); int n = s.countTokens(); String o = ""; while (s.hasMoreTokens()) o += "[" + s.nextToken() + "]"; return n + o; });
        t("scanner", () -> { Scanner s = new Scanner("12 foo 3.5 true\nrest of line"); s.useLocale(Locale.US); return s.nextInt() + s.next() + s.nextDouble() + s.nextBoolean() + "[" + s.nextLine() + "]" + s.nextLine() + s.hasNext(); });
        t("uri", () -> { URI u = URI.create("http://user@host:8080/a%20b/c?q=1#frag"); return u.getHost() + " " + u.getPort() + " " + u.getPath() + " " + u.getRawPath() + " " + u.getQuery() + u.getFragment() + u.getUserInfo() + " " + u.resolve("../d") + " " + URI.create("http://x/a/b/../c/./d").normalize(); });
        t("url", () -> { URL u = URI.create("https://example.org/p?x").toURL(); return u.getProtocol() + u.getDefaultPort() + u.getFile(); });
        t("enc", () -> URLEncoder.encode("a b&c=\u00e9", "UTF-8") + " " + URLDecoder.decode("a+b%26", StandardCharsets.UTF_8));
        t("inet", () -> InetAddress.getByName("127.0.0.1").isLoopbackAddress() + " " + InetAddress.getByAddress(new byte[]{10,0,0,1}).getHostAddress() + new InetSocketAddress("127.0.0.1", 80).getPort());
        t("socket", () -> { try (ServerSocket s = new ServerSocket(0)) { Thread th = new Thread(() -> { try (Socket c = s.accept()) { c.getOutputStream().write((new BufferedReader(new InputStreamReader(c.getInputStream())).readLine() + " pong\n").getBytes()); } catch (IOException e) {} }); th.start(); try (Socket c = new Socket("127.0.0.1", s.getLocalPort())) { c.getOutputStream().write("ping\n".getBytes()); return new BufferedReader(new InputStreamReader(c.getInputStream())).readLine(); } } });
        t("bb", () -> { ByteBuffer b = ByteBuffer.allocate(16); b.putInt(1).putShort((short)2).putDouble(1.5).flip(); int i = b.getInt(); b.order(ByteOrder.LITTLE_ENDIAN); short s = b.getShort(); b.order(ByteOrder.BIG_ENDIAN); return i + " " + s + " " + b.getDouble() + b + b.hasRemaining() + ByteBuffer.wrap(new byte[]{1,2,3}).slice(1,2) + ByteBuffer.allocateDirect(4).putInt(5).getInt(0); });
        t("underflow", () -> ByteBuffer.allocate(1).getInt());
        t("cs", () -> Arrays.toString("\u00e9\u20ac".getBytes("ISO-8859-1")) + Arrays.toString("\u00e9\u20ac".getBytes(StandardCharsets.UTF_16LE)) + new String(new byte[]{(byte)0xff, 65}, StandardCharsets.UTF_8).length() + Charset.forName("US-ASCII").encode("a\u00e9").limit() + StandardCharsets.UTF_8.decode(ByteBuffer.wrap("z\u20ac".getBytes("UTF-8"))) + Charset.defaultCharset());
        t("data", () -> { var bo = new ByteArrayOutputStream(); var d = new DataOutputStream(bo); d.writeInt(5); d.writeUTF("\u00e9"); d.writeDouble(2.5); d.writeChar('c'); d.writeLong(-2); var in = new DataInputStream(new ByteArrayInputStream(bo.toByteArray())); return in.readInt() + in.readUTF() + in.readDouble() + in.readChar() + in.readLong() + " " + bo.size(); });
        t("eof", () -> new DataInputStream(new ByteArrayInputStream(new byte[1])).readInt());
        t("rw2", () -> { var sw = new StringWriter(); try (var pw = new PrintWriter(sw)) { pw.printf("%d;", 1); pw.print(2.0); pw.println(new char[]{'a'}); } var br = new BufferedReader(new StringReader(sw.toString())); var pb = new PushbackReader(new StringReader("xy")); int c = pb.read(); pb.unread(c); return br.readLine() + (char)pb.read() + new SequenceInputStream(new ByteArrayInputStream(new byte[]{1}), new ByteArrayInputStream(new byte[]{2})).readAllBytes().length; });
        t("sysstuff", () -> (System.getProperty("line.separator").length()) + " " + System.getProperty("nope", "dflt") + (System.nanoTime() > 0) + (System.currentTimeMillis() > 1_600_000_000_000L) + (Runtime.getRuntime().availableProcessors() > 0) + (Runtime.getRuntime().totalMemory() > 0) + System.getenv().containsKey("PATH") + System.lineSeparator().equals("\n") + (System.identityHashCode("a") != 0));
    }
}
