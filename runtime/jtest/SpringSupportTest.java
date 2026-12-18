import java.lang.reflect.*;
import java.util.*;
import java.util.function.Supplier;

/** Things that Spring Boot needs from the interpreter: same output as the JVM. */
public class SpringSupportTest {
    interface Marker {}
    static class Impl implements Marker {}

    public static void main(String[] args) throws Exception {
        Object s = "abc";
        System.out.println(s.getClass().getName() + " " + s.toString().getClass().getName());
        System.out.println(Marker.class.isInterface() + " " + Impl.class.isInterface() + " " + Marker.class.isInstance(new Impl()) + " " + Impl.class.isInstance(s));
        Class<?>[] is = Impl.class.getInterfaces();
        System.out.println(is.length + " " + (is[0] == Marker.class));
        Supplier<String> sup = () -> "x";
        Object lam = (Runnable) () -> { };
        System.out.println(lam.equals(lam) + " " + (lam.hashCode() == lam.hashCode()) + " " + Runnable.class.isInstance(lam) + " " + sup.get());
        StringBuilder last = null;
        for (int i = 0; i < 3000; i++) { last = new StringBuilder(); last.append("n").append(i).append(';'); }
        List<StringBuilder> all = new ArrayList<>();
        for (int i = 0; i < 2000; i++) all.add(new StringBuilder("k").append(i));
        System.out.println(last + " " + all.get(0) + " " + all.get(1999) + " " + all.size());
        System.out.println((ProcessHandle.current().pid() > 0) + " " + Introspect.decap("FooBar") + " " + Introspect.decap("URL"));
        System.out.println(Class.forName("SpringSupportTest$Impl") == Impl.class);
        Object lam2 = (Runnable) () -> { };
        System.out.println((lam2 instanceof Runnable) + " " + (lam2 instanceof java.util.Optional) + " " + (lam2 instanceof String) + " " + (lam2 instanceof Object));
        java.lang.reflect.InvocationHandler ih = (px, m, ar) -> m.getName();
        Object px = java.lang.reflect.Proxy.newProxyInstance(SpringSupportTest.class.getClassLoader(), new Class<?>[] { Runnable.class, java.util.function.Supplier.class }, ih);
        System.out.println((px instanceof Runnable) + " " + (px instanceof java.util.function.Supplier) + " " + (px instanceof String) + " " + java.util.function.Supplier.class.isInstance(px) + " " + ((java.util.function.Supplier<?>) px).get());
        int distinct = 0;
        for (int i = 0; i < 600; i++) { Object o = java.lang.reflect.Proxy.newProxyInstance(SpringSupportTest.class.getClassLoader(), new Class<?>[] { Runnable.class }, ih); if (java.lang.reflect.Proxy.isProxyClass(o.getClass()) && o instanceof Runnable) distinct++; }
        System.out.println(distinct);
        Class<?> pb = boolean.class;
        java.lang.reflect.Method pm = Prim.class.getMethod("setFlag", boolean.class);
        Object tv = Boolean.TRUE;
        System.out.println(pb.isPrimitive() + " " + int.class.isPrimitive() + " " + String.class.isPrimitive() + " " + int[].class.isPrimitive() + " " + (pb == pm.getParameterTypes()[0]) + " " + (pb == Boolean.TYPE)
                + " " + pb.isInstance(tv) + " " + pb.isAssignableFrom(Boolean.class) + " " + (tv.getClass() == Boolean.class));
        StringBuilder boxes = new StringBuilder();
        for (Class<?> pc : new Class<?>[] { boolean.class, byte.class, char.class, short.class, int.class, float.class, double.class }) {
            Object pv = java.lang.reflect.Array.get(java.lang.reflect.Array.newInstance(pc, 1), 0);
            boxes.append(pv == null ? "null" : pv.getClass().getSimpleName()).append(' ');
        }
        System.out.println(boxes.toString().trim());
        StringBuilder defs = new StringBuilder();
        java.lang.reflect.Method[] dm = Cfg.class.getDeclaredMethods();
        java.util.Arrays.sort(dm, java.util.Comparator.comparing(java.lang.reflect.Method::getName));
        for (java.lang.reflect.Method m : dm) {
            Object dv = m.getDefaultValue();
            defs.append(m.getName()).append('=').append(dv instanceof Object[] oa ? java.util.Arrays.toString(oa) : String.valueOf(dv)).append(dv == null ? "" : ":" + (dv instanceof Object[] ? "arr" : dv.getClass().getSimpleName())).append(' ');
        }
        System.out.println(defs.toString().trim());
        java.util.ResourceBundle rb = java.util.ResourceBundle.getBundle("springsupport.Texts");
        System.out.println(rb.getString("hello") + " " + rb.getString("two") + " " + rb.containsKey("none") + " " + (rb == java.util.ResourceBundle.getBundle("springsupport.Texts", java.util.Locale.ROOT)) + " [" + rb.getLocale() + "] " + rb.getBaseBundleName());
        try { java.util.ResourceBundle.getBundle("springsupport.Missing"); } catch (java.util.MissingResourceException e) { System.out.println("missing"); }
        Package pk = SpringSupportTest.class.getPackage();
        Package pk2 = java.util.List.class.getPackage();
        System.out.println((pk == null ? "nopkg" : "[" + pk.getName() + "]") + " " + pk2.getName() + " " + pk2.getImplementationVersion() + " " + (pk2 == java.util.Map.class.getPackage()) + " " + int.class.getPackage());
        System.out.println((ModuleLayer.boot() != null) + " " + ModuleLayer.boot().findModule("no.such.module").isPresent());
        { java.nio.file.Path tp = java.nio.file.Paths.get("."); System.out.println(java.nio.file.Files.isDirectory(tp) + " " + java.nio.file.Files.exists(tp.resolve("no-such-file-xyz"))); }
        System.out.println(TagImpl.TAG + " " + TagImpl.TAG.length() + " " + new TagImpl().tag());
        { Object zero = 0; System.out.println(Integer.class.cast(zero) + " " + Integer.class.isInstance(zero) + " " + Number.class.isInstance(zero) + " " + String.class.isInstance(zero)); }
        {
            java.lang.reflect.Method gm = null;
            for (java.lang.reflect.Method x : GenericHolder.class.getDeclaredMethods()) if (x.getName().equals("m")) gm = x;
            for (java.lang.reflect.Type t : gm.getGenericParameterTypes()) System.out.println(t.getTypeName());
            System.out.println(gm.getGenericReturnType().getTypeName());
            java.lang.reflect.Type ft = GenericHolder.class.getField("items").getGenericType();
            System.out.println(ft.getTypeName() + " " + (ft instanceof java.lang.reflect.ParameterizedType pt ? pt.getActualTypeArguments()[0].getTypeName() : "-"));
            System.out.println(GenericHolder.class.getDeclaredConstructors()[0].getGenericParameterTypes()[0].getTypeName());
        }
        {
            Outer<String> o = new Outer<>();
            Outer<String>.Inner in = o.new Inner();
            System.out.println(Outer.Inner.class.getDeclaringClass().getSimpleName() + " " + Outer.Inner.class.getEnclosingClass().getSimpleName() + " " + in.getClass().getEnclosingClass().getSimpleName());
            System.out.println(Outer.Inner.class.getDeclaredField("val").getGenericType().getTypeName() + " " + Outer.Inner.class.getDeclaredMethod("get").getGenericReturnType().getTypeName());
            Runnable r = new Runnable() { public void run() {} };
            System.out.println(r.getClass().getEnclosingClass().getSimpleName() + " " + r.getClass().getEnclosingMethod().getName() + " " + (Outer.class.getDeclaringClass() == null));
        }
        {
            byte[] gz = { 31,-117,8,0,0,0,0,0,2,-1,75,76,74,78,-124,33,-123,-100,-52,-68,84,-123,-4,52,-123,-110,-44,-118,18,29,-123,-94,-44,-126,-44,-60,-110,-44,20,56,-125,43,113,84,-15,-88,-30,81,-59,-44,86,12,0,111,-77,-16,62,-124,3,0,0 };
            try (java.util.zip.GZIPInputStream gi = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz))) {
                byte[] un = gi.readAllBytes();
                System.out.println(gz.length + " " + un.length + " " + new String(un, 0, 12));
            }
            byte[] zl = { 120,-100,75,76,74,78,-124,33,-123,-100,-52,-68,84,-123,-4,52,-123,-110,-44,-118,18,29,-123,-94,-44,-126,-44,-60,-110,-44,20,56,-125,43,113,84,-15,-88,-30,81,-59,-44,86,12,0,-24,16,69,96 };
            java.util.zip.Inflater inf = new java.util.zip.Inflater(); inf.setInput(zl); byte[] ib = new byte[2000]; int n = inf.inflate(ib);
            System.out.println(n + " " + new String(ib, 0, 6) + " " + inf.finished() + " " + inf.getTotalIn()); inf.end();
            try { java.util.zip.Inflater bad = new java.util.zip.Inflater(); bad.setInput(new byte[]{1, 2, 3, 4, 5}); bad.inflate(new byte[10]); } catch (java.util.zip.DataFormatException e) { System.out.println("DFE " + e.getMessage()); }
        }
        {
            Svc sv = (Svc) java.lang.reflect.Proxy.newProxyInstance(SpringSupportTest.class.getClassLoader(), new Class<?>[] { Svc.class }, (pxy, mt, ar) ->
                mt.getName() + " " + mt.getParameterTypes().length + " " + mt.getParameterTypes()[0].getSimpleName() + " " + mt.getReturnType().getSimpleName() + " " + mt.getDeclaringClass().getSimpleName() + " " + ar[0] + " " + ar[1]);
            System.out.println(sv.call("p", 7));
        }
        {
            java.lang.invoke.MethodHandles.Lookup lk = java.lang.invoke.MethodHandles.lookup();
            System.out.println(lk.findClass("java.util.ArrayList").getSimpleName() + " " + lk.findClass("SpringSupportTest$Svc").getSimpleName());
            try { lk.findClass("no.such.Type"); } catch (ClassNotFoundException e) { System.out.println("CNFE"); }
        }
        { java.util.ServiceLoader<Svc> sl = java.util.ServiceLoader.load(Svc.class); System.out.println(sl.stream().count() + " " + sl.findFirst().isPresent() + " " + sl.iterator().hasNext()); }
        System.out.println(Mode.class.isEnum() + " " + Cfg.class.isAnnotation() + " " + Cfg.class.isInterface() + " " + Mode.class.isAnnotation() + " " + (Mode.class.getModifiers() & 0x4000) + " " + String.class.isEnum());
        { java.util.TreeMap<String,Integer> tm = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER); tm.put("b", 1); tm.put("A", 2); tm.put("B", 3); System.out.println(tm + " " + String.CASE_INSENSITIVE_ORDER.compare("abc", "ABD")); }
        System.out.println(Svc.class.getSuperclass() + " " + Svc.class.getMethods().length);
        {
            Ann an = AnnHolder.class.getAnnotation(Ann.class);
            System.out.println(an.name() + " " + an.n() + " " + an.mode() + " " + an.type().getSimpleName() + " " + an.tags().length + an.tags()[1] + " " + an.inner().v() + " " + an.annotationType().getSimpleName());
            System.out.println(AnnSub.class.getAnnotation(Ann.class) != null);
            System.out.println(AnnSub.class.getDeclaredAnnotations().length + " " + AnnSub.class.getAnnotations().length + " " + AnnHolder.class.isAnnotationPresent(Ann.class) + " " + AnnHolder.class.isAnnotationPresent(Deprecated.class));
            Method am = AnnHolder.class.getDeclaredMethod("m", String.class, int.class);
            System.out.println(am.getAnnotation(Ann.class).name() + " " + am.getAnnotation(Ann.class).n() + " " + am.getAnnotations().length + " " + am.getParameterAnnotations()[0].length + " " + am.getParameterAnnotations()[1].length + " " + ((Ann) am.getParameterAnnotations()[0][0]).name());
            Field af = AnnHolder.class.getDeclaredField("f");
            System.out.println(af.getAnnotation(Ann.class).name() + " " + af.isAnnotationPresent(Ann.class) + " " + AnnHolder.class.getDeclaredField("g").getAnnotations().length);
            System.out.println(AnnHolder.class.getDeclaredConstructor().getAnnotation(Ann.class).name());
        }
        { AnnotatedElement ae = AnnHolder.class; System.out.println(ae.getDeclaredAnnotations().length + " " + ae.getAnnotations().length + " " + (ae.getAnnotation(Ann.class) != null) + " " + ae.isAnnotationPresent(Ann.class)); }
        { Ann an2 = AnnHolder.class.getAnnotation(Ann.class); InvocationHandler ih2 = Proxy.getInvocationHandler(an2); try { System.out.println(ih2.invoke(an2, Ann.class.getDeclaredMethod("name"), null)); } catch (Throwable t) { System.out.println(t); } }
        try { Ann an3 = AnnHolder.class.getAnnotation(Ann.class); System.out.println(Ann.class.getMethod("name").invoke(an3) + " " + Ann.class.getMethod("n").invoke(an3) + " " + ((String[]) Ann.class.getMethod("tags").invoke(an3)).length); } catch (Exception e) { System.out.println(e); }
        { Class<?>[] nm = AnnHolder.class.getNestMembers(); System.out.println(nm.length + " " + nm[0].getSimpleName()); }
        { java.util.Map<Method, String> mm = new java.util.HashMap<>(); for (Method x : Runnable.class.getMethods()) mm.put(x, x.getName());
          Runnable pr = (Runnable) Proxy.newProxyInstance(SpringSupportTest.class.getClassLoader(), new Class<?>[]{Runnable.class}, (p0, m0, a0) -> { System.out.println("proxy " + mm.get(m0) + " " + m0.equals(Runnable.class.getMethods()[0])); return null; });
          pr.run(); }
        { java.util.List<java.util.List<String>> ll = new java.util.ArrayList<>(); ll.add(java.util.Arrays.asList("a", "b")); ll.add(new java.util.ArrayList<>());
          System.out.println(ll.stream().map(java.util.List::size).reduce(0, (x, y) -> x + y) + " " + ll.stream().map(java.util.List::size).reduce(0, Integer::sum)); }
        System.out.println(java.util.Arrays.toString(new Object[]{"x", 5, long.class, String.class, 1.5, null}));
        { Constructor<?> k0 = AnnHolder.class.getDeclaredConstructors()[0]; System.out.println(k0.getAnnotatedReceiverType() + " " + (k0.getAnnotatedReturnType() != null)); }
        try { Object o9 = new java.util.ArrayList<>(java.util.Arrays.asList(1, 2)); System.out.println(java.util.Collection.class.getMethod("size").invoke(o9) + " " + Object.class.getMethod("toString").invoke(o9)); } catch (Exception e) { System.out.println(e); }
        System.out.println(Object[].class.isAssignableFrom(String[].class) + " " + Object[].class.isAssignableFrom(int[].class) + " " + Object.class.isAssignableFrom(int[].class) + " " + String[].class.isAssignableFrom(Object[].class) + " " + Object[][].class.isAssignableFrom(String[][].class) + " " + java.io.Serializable.class.isAssignableFrom(String[].class) + " " + CharSequence[].class.isAssignableFrom(String[].class));
        interface DmA { default String who() { return "A"; } }
        interface DmB extends DmA { default String who() { return "B"; } }
        interface DmC extends DmB {}
        interface DmD extends DmA {}
        class DmX implements DmD, DmC {}
        DmA dmx = new DmX();
        System.out.println(dmx.who() + " " + new DmX().who());
        interface SamAcc { void accept(int i, String s);
            default void each(String[] cols, String p) { java.util.function.BiConsumer<Integer, String> bc = this::accept; for (int i = 0; i < cols.length; i++) bc.accept(i, p + cols[i]); } }
        java.util.List<String> samOut = new java.util.ArrayList<>();
        SamAcc sam = (i, sv) -> samOut.add(i + ":" + sv);
        sam.each(new String[]{"x", "y"}, "k");
        System.out.println(samOut);
        interface DnA { default int cnt() { return 0; } }
        interface DnB extends DnA { default int cnt() { return 1; } }
        abstract class DnBase implements DnA {}
        class DnImpl extends DnBase implements DnB {}
        System.out.println(new DnImpl().cnt());
        interface PxBase {}
        interface PxSub extends PxBase, AutoCloseable {}
        Object pxo = java.lang.reflect.Proxy.newProxyInstance(SpringSupportTest.class.getClassLoader(), new Class<?>[]{PxSub.class, Runnable.class}, (pp, mm, aa) -> null);
        System.out.println((pxo instanceof PxBase) + " " + PxBase.class.isInstance(pxo) + " " + AutoCloseable.class.isInstance(pxo) + " " + java.util.Arrays.toString(pxo.getClass().getInterfaces()) + " " + PxBase.class.isAssignableFrom(pxo.getClass()) + " " + (PxBase.class.cast(pxo) == pxo) + " " + pxo.getClass().isInstance(pxo));
        Object pxr = java.lang.reflect.Proxy.newProxyInstance(SpringSupportTest.class.getClassLoader(), new Class<?>[]{java.util.function.Supplier.class}, (pp, mm, aa) -> "via " + mm.getName());
        java.util.function.Function<java.util.function.Supplier<String>, String> pxf = java.util.function.Supplier::get;
        System.out.println(pxf.apply((java.util.function.Supplier<String>) pxr) + " " + java.util.stream.Stream.of(pxr).map(o -> ((java.util.function.Supplier<?>) o)).map(java.util.function.Supplier::get).toList());
        interface ItSub<T> extends Iterable<T> { }
        java.util.List<String> itl = new java.util.ArrayList<>(java.util.List.of("x"));
        ItSub<String> itsub = itl::iterator;
        System.out.println(java.util.stream.StreamSupport.stream(itsub.spliterator(), false).findFirst().isPresent() + " " + itsub.spliterator().getClass().getSimpleName());
        class MrBase { String who() { return "base"; } }
        class MrSub extends MrBase { @Override String who() { return "sub"; } }
        java.util.function.Function<MrBase, String> mrf = MrBase::who;
        System.out.println(mrf.apply(new MrSub()) + " " + mrf.apply(new MrBase()) + " " + java.util.Optional.of(new MrSub()).map(MrBase::who).get());
        System.out.println(Long.toString(1234567L, 35) + " " + Long.toString(-99L, 7) + " " + Long.toString(Long.MIN_VALUE, 36) + " " + Long.toString(0L, 2) + " " + new java.math.BigInteger("324860868455255813486776152106561994547").toString(35));
        Module modx = String.class.getModule(); System.out.println((modx != null) + " " + modx.isExported("java.util") + " " + SpringSupportTest.class.getModule().isExported("x", modx));
        { String nz = "abc" + "\0"; char[] nzc = nz.toCharArray(); System.out.println(nz.length() + " " + nzc.length + " " + (int) nzc[3] + " " + (int) nz.charAt(3) + " " + new StringBuilder("q").append((char) 0).length()); }
        { java.lang.reflect.Method tm = TaHolder.class.getDeclaredMethod("m", String.class, String.class);
          java.lang.reflect.Parameter[] tps = tm.getParameters();
          System.out.println(tps[0].getAnnotatedType().isAnnotationPresent(TaMark.class) + " " + tps[1].getAnnotatedType().isAnnotationPresent(TaMark.class) + " " + tm.getAnnotatedReturnType().isAnnotationPresent(TaMark.class) + " " + (tps[0].getAnnotatedType().getType() == String.class) + " " + TaHolder.class.getDeclaredField("f").getAnnotatedType().getAnnotations().length); }
        { Object lz = LongZero.class.getMethod("count").invoke(new LongZeroImpl());
          LongZero lzp = (LongZero) java.lang.reflect.Proxy.newProxyInstance(LongZero.class.getClassLoader(), new Class[] { LongZero.class }, (pxl, mm, ag) -> mm.getName().equals("add") ? (Object) ((Long) ag[0] + (Long) ag[1]) : (Object) 0L);
          System.out.println((lz == null) + " " + lz + " " + lzp.count() + " " + lzp.add(5000000000L, 7L)); }
        if (java.io.File.separatorChar == '/') {   // sockets: a ServerSocketChannel, a SocketChannel and a Selector on the loopback
            try { System.out.println("net " + netEcho()); } catch (Exception e) { System.out.println("net failed " + e); }
        }
        System.out.println("hidden static " + HideB.INSTANCE.n() + " " + HideA.INSTANCE.n());
        try {
            java.lang.invoke.MethodHandle uc = java.lang.invoke.MethodHandles.lookup().unreflectConstructor(HideA.class.getDeclaredConstructor());
            System.out.println("unreflectConstructor " + ((Object) uc.invoke()).getClass().getSimpleName());
        } catch (Throwable e) { System.out.println("unreflectConstructor failed " + e); }
        {   // %t and %a go to the Formatter of the JDK
            java.time.LocalDate fd = java.time.LocalDate.of(2026, 3, 9); java.time.LocalTime ft = java.time.LocalTime.of(14, 5, 7);
            System.out.println(String.format(java.util.Locale.US, "fmt %tY-%<tm-%<td %<tB %<tA %<tj|%tT %<tp %<tI|%a %A %a", fd, ft, 1.0, 255.5, -2.25));
        }
        if (java.io.File.separatorChar == '/') {   // java.nio.file: the Path of the JDK (sun.nio.fs) as bytecode
            try {
                java.nio.file.Path root = java.nio.file.Files.createTempDirectory("nabuPath");
                java.nio.file.Path pa = java.nio.file.Path.of("/a/b/../c/d.txt");
                Object po = pa;
                System.out.println("path " + (po instanceof java.nio.file.Path) + " " + pa.getFileName() + " " + pa.getParent() + " " + pa.getNameCount() + " " + pa.normalize() + " " + pa.startsWith("/a") + " " + pa.startsWith("/a/b/../c/d.tx") + " " + pa.endsWith("c/d.txt")
                        + " " + java.nio.file.Path.of("/x/y").relativize(java.nio.file.Path.of("/x/z/w")) + " " + java.nio.file.Path.of("/a/b").equals(java.nio.file.Path.of("/a/b")) + " " + java.nio.file.Path.of("/a/b").compareTo(java.nio.file.Path.of("/a/c")));
                java.nio.file.Path f = root.resolve("sub/dir").resolve("f.txt");
                java.nio.file.Files.createDirectories(f.getParent());
                java.nio.file.Files.writeString(f, "hello\nworld\n");
                java.nio.file.Files.copy(f, root.resolve("copy.txt"));
                java.nio.file.Files.move(root.resolve("copy.txt"), root.resolve("sub/moved.txt"));
                java.nio.file.Files.createSymbolicLink(root.resolve("ln"), f.getParent());
                java.util.List<String> seen = new ArrayList<>();
                java.nio.file.Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                    public java.nio.file.FileVisitResult visitFile(java.nio.file.Path q, java.nio.file.attribute.BasicFileAttributes at) { seen.add(root.relativize(q) + ":" + (at.isSymbolicLink() ? "link" : String.valueOf(at.size()))); return java.nio.file.FileVisitResult.CONTINUE; } });
                java.util.Collections.sort(seen);
                System.out.println("path " + java.nio.file.Files.readAllLines(f) + " " + java.nio.file.Files.size(f) + " " + seen + " " + java.nio.file.Files.isSymbolicLink(root.resolve("ln")) + " " + java.nio.file.Files.readSymbolicLink(root.resolve("ln")).equals(f.getParent()));
                try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(f, java.nio.file.StandardOpenOption.READ, java.nio.file.StandardOpenOption.WRITE)) {
                    ch.position(6); java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(5); ch.read(bb); ch.write(java.nio.ByteBuffer.wrap("!".getBytes()), ch.size());
                    System.out.println("path " + new String(bb.array()) + " " + ch.size() + " " + ch.position());
                }
                try { java.nio.file.Files.readString(root.resolve("none")); } catch (java.nio.file.NoSuchFileException e) { System.out.println("path nosuch " + root.relativize(java.nio.file.Path.of(e.getFile()))); }
                try (java.util.stream.Stream<java.nio.file.Path> w = java.nio.file.Files.walk(root)) { w.sorted(java.util.Comparator.reverseOrder()).forEach(q -> q.toFile().delete()); }
                System.out.println("path cleaned " + java.nio.file.Files.exists(root));
            } catch (Exception e) { System.out.println("path failed " + e); }
        }
        {   // deprecated String.getBytes(int, int, byte[], int)
            byte[] gb = new byte[5]; "h\u00e9llo".getBytes(1, 4, gb, 1);
            System.out.println("getBytes " + java.util.Arrays.toString(gb));
        }
        {   // stack traces: lines of the bytecode, causes, native frames, and compiled (JIT) methods (their frames have names only)
            try { traceA(); } catch (RuntimeException e) {
                StackTraceElement[] st = e.getStackTrace();
                System.out.println("trace " + st[0].getMethodName() + ":" + st[0].getLineNumber() + " " + st[1].getMethodName() + ":" + st[1].getLineNumber());
                StackTraceElement[] ct = e.getCause().getStackTrace();
                System.out.println("cause " + ct[0].getMethodName() + ":" + ct[0].getLineNumber() + " " + ct[1].getMethodName() + ":" + ct[1].getLineNumber() + " " + ct[2].getMethodName() + ":" + ct[2].getLineNumber());
            }
            try { traceD(); } catch (ArrayIndexOutOfBoundsException e) { System.out.println("aioobe " + e.getStackTrace()[0].getMethodName() + ":" + e.getStackTrace()[0].getLineNumber()); }
            try { System.arraycopy(new int[1], 0, new int[1], 0, 5); } catch (ArrayIndexOutOfBoundsException e) {
                StackTraceElement t = e.getStackTrace()[0];
                System.out.println("native " + t.getClassName() + "." + t.getMethodName() + " " + t.isNativeMethod() + " " + t.getLineNumber());
            }
            String names = "";
            for (int i = 0; i < 3000; i++) {
                try { traceA(); } catch (RuntimeException e) {
                    names = e.getStackTrace()[0].getMethodName() + "," + e.getStackTrace()[1].getMethodName() + "," + e.getCause().getStackTrace()[0].getMethodName()
                        + "," + e.getCause().getStackTrace()[1].getMethodName() + "," + e.getCause().getStackTrace()[2].getMethodName();
                }
            }
            System.out.println("hot " + names);
        }
        {   // helpful NullPointerException messages
            NpeHolder h = new NpeHolder(); String[] sa = new String[1];
            Runnable[] npes = {
                () -> npe1(null), () -> npe2(), () -> npe3(), () -> npe4(h), () -> npe5(h), () -> npe6(sa), () -> npe7(null), () -> npe8(null),
                () -> npe9(h), () -> npe10(null), () -> npe11(), () -> npe12(), () -> npe13(null, 1L), () -> npe14(h), () -> npe15(h, 1L, null),
                () -> npe16(h), () -> npe17(null)
            };
            for (int i = 0; i < npes.length; i++) {
                try { npes[i].run(); System.out.println("npe " + i + " none"); } catch (NullPointerException e) { System.out.println("npe " + i + " " + e.getMessage()); }
            }
        }
        {   // record components through reflection (Jackson and Spring read a record's properties from them)
            var rcs = RecPet.class.getRecordComponents();
            StringBuilder rsb = new StringBuilder("record " + RecPet.class.isRecord() + " " + String.class.isRecord() + " " + rcs.length);
            for (var rc : rcs) rsb.append(' ').append(rc.getName()).append(':').append(rc.getType().getSimpleName()).append(':').append(rc.getAccessor().getName());
            System.out.println(rsb + " " + (String.class.getRecordComponents() == null));
            try { System.out.println("record call " + rcs[0].getAccessor().invoke(new RecPet(7L, "x", java.util.List.of()))); } catch (Exception e) { System.out.println("record call failed " + e); }
        }
        {   // case mapping with more than one char or a context
            String lo = "\u0130".toLowerCase();
            System.out.println("lower " + lo.length() + " " + (int) lo.charAt(0) + " " + "\u03a3\u0391\u03a3 \u0391\u03a3".toLowerCase().equals("\u03c3\u03b1\u03c2 \u03b1\u03c2") + " " + "\u00df".toUpperCase());
        }
        {   // exceptions and messages of the JDK
            Runnable[] exs = {
                () -> "abc".substring(5), () -> "abc".substring(2, 1), () -> "abc".charAt(5), () -> "abc".charAt(-1), () -> "abc".codePointAt(7),
                () -> new StringBuilder("abc").charAt(5), () -> new StringBuilder("abc").setCharAt(5, 'x'), () -> new StringBuilder("abc").insert(9, "x"),
                () -> new StringBuilder("abc").deleteCharAt(9), () -> new StringBuilder("abc").delete(5, 6), () -> new StringBuilder("abc").substring(5),
                () -> { int[] n = new int[Integer.parseInt("-1")]; }, () -> System.arraycopy(new int[2], 0, new int[1], 0, 2), () -> System.arraycopy(new int[2], 0, new long[2], 0, 2),
                () -> System.arraycopy(new int[2], -1, new int[2], 0, 1), () -> Double.parseDouble("abc"), () -> Double.parseDouble(""), () -> "a".repeat(-1),
                () -> { long z = Long.parseLong("0"); long r = 5L % z; }, () -> String.format("%d", "x"), () -> String.format("%s %s", "x"), () -> String.format("%q", 1) };
            for (Runnable r : exs) { try { r.run(); System.out.println("exc none"); } catch (RuntimeException e) { System.out.println("exc " + e.getClass().getSimpleName() + ": " + e.getMessage()); } }
        }
        {   // checkcast throws a ClassCastException
            Object cs = "str", ci = 5, cl = 5L, ca = new int[1], co = new Object();
            Runnable[] casts = {
                () -> { String v = (String) ci; }, () -> { Integer v = (Integer) cl; },
                () -> { String v = (String) co; }, () -> { String v = (String) ca; }, () -> { Runnable v = (Runnable) co; },
                () -> { Map<?, ?> v = (Map<?, ?>) new ArrayList<String>(); }, () -> { Comparable<?> v = (Comparable<?>) cs; },
                () -> { String v = (String) null; }, () -> { List<?> v = (List<?>) new ArrayList<String>(); } };
            StringBuilder cb = new StringBuilder("cast");
            for (Runnable r : casts) { try { r.run(); cb.append(" ok"); } catch (ClassCastException e) { cb.append(" CCE"); } }
            System.out.println(cb);
            try { String v = (String) co; } catch (ClassCastException e) { System.out.println("cast " + e.getMessage()); }
        }
        {   // a Long is not an Integer
            Object l5 = 5L, i5 = 5, l0 = 0L, i0 = 0, big = 1L << 40, neg = -7L;
            System.out.println("long " + (l5 instanceof Long) + " " + (i5 instanceof Long) + " " + (l0 instanceof Long) + " " + (i0 instanceof Long) + " " + (l5 instanceof Integer) + " " + (i5 instanceof Integer) + " " + (l0 instanceof Integer) + " " + (big instanceof Long) + " " + (neg instanceof Long));
            System.out.println("long " + l5.getClass().getSimpleName() + " " + i5.getClass().getSimpleName() + " " + l0.getClass().getSimpleName() + " " + i0.getClass().getSimpleName() + " " + big.getClass().getSimpleName());
            System.out.println("long " + l5.equals(i5) + " " + i5.equals(l5) + " " + l5.equals(5L) + " " + l0.equals(0L) + " " + l0.equals(i0) + " " + i0.equals(l0) + " " + big.equals(1L << 40));
            Object c1 = 100L, c2 = 100L, d1 = 1000L, d2 = 1000L;
            System.out.println("long " + (c1 == c2) + " " + (d1 == d2) + " " + c1.hashCode() + " " + big.hashCode() + " " + neg.hashCode());
            Map<Object, String> lm = new HashMap<>();
            lm.put(1, "int"); lm.put(1L, "long"); lm.put(0, "zi"); lm.put(0L, "zl");
            System.out.println("long " + lm.size() + " " + lm.get(1) + " " + lm.get(1L) + " " + lm.get(0) + " " + lm.get(0L));
            Number[] ns = { 1, 2L, 3.0, 4f, (short) 5, (byte) 6 };
            StringBuilder nsb = new StringBuilder("long");
            for (Number n : ns) nsb.append(' ').append(n.getClass().getSimpleName()).append(n.longValue());
            System.out.println(nsb);
            Long boxed = Long.valueOf(42); long un = boxed;
            System.out.println("long " + boxed + " " + (un + 1) + " " + boxed.compareTo(41L) + " " + Long.valueOf(7).equals(7L) + " " + String.valueOf((Object) 9L) + " " + Objects.equals(3L, 3));
        }
        System.err.println("to stderr");
    }

    public enum Mode { PROXY, ASPECTJ }
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
    public @interface Cfg { int order() default 7; String name() default "x"; boolean flag() default true; Class<?> type() default String.class; String[] tags() default {"a", "b"}; Mode mode() default Mode.ASPECTJ; double ratio() default 0.5; char ch() default 'q'; int none(); }
    public static class Prim { public boolean flag; public void setFlag(boolean b) { flag = b; } }

    static class Introspect {
        static String decap(String n) { return n.length() > 1 && Character.isUpperCase(n.charAt(0)) && Character.isUpperCase(n.charAt(1)) ? n : Character.toLowerCase(n.charAt(0)) + n.substring(1); }
    }
    interface HasTag { String TAG = String.valueOf(System.getProperty("no.such.prop", "tag") + "!"); }
    static class TagImpl implements HasTag { String tag() { return TAG; } }
    public static class GenericHolder {
        public java.util.List<String> items;
        public GenericHolder(java.util.function.Supplier<java.util.Map<String, Integer>> sup) {}
        public java.util.Optional<String> m(java.util.Map<String, Integer> a, java.util.List<? extends Number> b, String c) { return null; }
    }
    public static class Outer<V> {
        public class Inner { public V val; public V get() { return val; } }
    }
    public interface Svc { String call(String a, int b); }

    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @java.lang.annotation.Inherited @interface Ann {
        String name() default "dflt"; int n() default 7; AMode mode() default AMode.A; Class<?> type() default Object.class; String[] tags() default { "x", "y" }; Inner inner() default @Inner(v = 3);
    }
    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface Inner { int v(); }
    enum AMode { A, B }
    @Ann(name = "cls", mode = AMode.B, type = String.class, tags = { "p", "q", "r" }) static class AnnHolder {
        @Ann(name = "field") String f; String g;
        @Ann(name = "ctor") AnnHolder() { }
        @Ann(name = "meth", n = 9) void m(@Ann(name = "par") String a, int b) { }
    }
    static class AnnSub extends AnnHolder { }
    @java.lang.annotation.Target(java.lang.annotation.ElementType.TYPE_USE) @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME) @interface TaMark {}
    static class TaHolder { @TaMark String f; @TaMark String m(@TaMark String a, String b) { return a; } }
    public static class HideA { public static final HideA INSTANCE = new HideA(); String n() { return "A"; } }
    public static class HideB extends HideA { public static final HideB INSTANCE = new HideB(); String n() { return "B"; } }
    public interface LongZero { long count(); long add(long a, long b); }
    public static class LongZeroImpl implements LongZero { public long count() { return 0L; } public long add(long a, long b) { return a + b; } }
    record RecPet(long id, String name, java.util.List<String> tags) { static int COUNT; }
    static class NpeHolder { String name; int[] arr; NpeHolder next; static NpeHolder SH; void call(long l, String s, int[] a) { } String inst() { return null; } }
    static String npeRet() { return null; }
    static void npe1(String s) { s.length(); }
    static void npe2() { String s = null; s.length(); }
    static void npe3() { npeRet().length(); }
    static void npe4(NpeHolder h) { h.next.name = "x"; }
    static void npe5(NpeHolder h) { int x = h.arr[2]; }
    static void npe6(String[] a) { a[0].length(); }
    static void npe7(int[] a) { a[1] = 3; }
    static void npe8(int[] a) { int l = a.length; }
    static void npe9(NpeHolder h) { h.name.concat(npeRet()); }
    static void npe10(NpeHolder h) { }
    static void npe11() { throw null; }
    static void npe12() { NpeHolder.SH.name = ""; }
    static void npe13(NpeHolder h, long l) { h.call(l, "a", new int[0]); }
    static void npe14(NpeHolder h) { h.inst().length(); }
    static void npe15(NpeHolder h, long l, String s) { s.isEmpty(); }
    static void npe16(NpeHolder h) { long x = h.arr[0]; }
    static void npe17(Object o) { o.hashCode(); }
    static void traceC() { throw new IllegalStateException("boom"); }
    static void traceB() { traceC(); }
    static void traceA() { try { traceB(); } catch (RuntimeException e) { throw new RuntimeException("wrapped", e); } }
    static void traceD() { int[] x = new int[1]; x[3] = 1; }

    static String netEcho() throws Exception {
        java.nio.channels.ServerSocketChannel server = java.nio.channels.ServerSocketChannel.open();
        server.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0));
        int port = ((java.net.InetSocketAddress) server.getLocalAddress()).getPort();
        Thread t = new Thread(() -> {
            try (java.nio.channels.SocketChannel c = server.accept()) {
                java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(64);
                c.read(b); b.flip(); c.write(b);
            } catch (Exception e) { e.printStackTrace(); }
        });
        t.start();
        String echoed;
        try (java.nio.channels.SocketChannel c = java.nio.channels.SocketChannel.open(new java.net.InetSocketAddress("127.0.0.1", port))) {
            c.write(java.nio.ByteBuffer.wrap("hello".getBytes()));
            java.nio.ByteBuffer r = java.nio.ByteBuffer.allocate(64);
            c.read(r); r.flip();
            echoed = new String(r.array(), 0, r.limit());
        }
        t.join();
        server.configureBlocking(false);
        java.nio.channels.Selector sel = java.nio.channels.Selector.open();
        server.register(sel, java.nio.channels.SelectionKey.OP_ACCEPT);
        int none = sel.selectNow();
        java.nio.channels.SocketChannel c2 = java.nio.channels.SocketChannel.open(new java.net.InetSocketAddress("127.0.0.1", port));
        int one = sel.select(5000);
        java.nio.channels.SocketChannel acc = server.accept();
        boolean ok = acc != null && ((java.net.InetSocketAddress) acc.getRemoteAddress()).getAddress().isLoopbackAddress();
        c2.close(); if (acc != null) acc.close(); sel.close(); server.close();
        return echoed + " " + none + " " + one + " " + ok;
    }
}
