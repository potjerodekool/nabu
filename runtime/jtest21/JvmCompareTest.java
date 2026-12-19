import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.util.regex.*;
import java.time.*;
import java.text.*;
import java.math.*;

public class JvmCompareTest {
    static class N {}
    interface I { default String n() { return "I"; } }
    sealed interface Shape {} record Sq(double s) implements Shape {} record Circ(double r, boolean b) implements Shape {}

    static void cls(Class<?> c) {
        System.out.println(c.getName() + " s=" + c.getSimpleName() + " c=" + c.getCanonicalName() + " l=" + c.isLocalClass() + " a=" + c.isAnonymousClass() + " m=" + c.isMemberClass());
    }
    static void thrower(int a) throws java.io.IOException {}

    public static void main(String[] args) throws Exception {
        record P(int a) {}
        class L {}
        cls(P.class); cls(L.class); cls(N.class); cls(new Object() {}.getClass()); cls(int[].class);
        System.out.println(new P(1));
        System.out.println(Math.cbrt(2) + " " + Math.cbrt(27) + " " + Math.cbrt(3.5));
        System.out.println(JvmCompareTest.class.getDeclaredMethod("thrower", int.class));
        System.out.println(java.util.Arrays.stream(new Class<?>[] {String.class, int[].class}).map(java.lang.reflect.Type::getTypeName).toList());
        System.out.println(Shape.class.isSealed() + " " + Arrays.stream(Shape.class.getPermittedSubclasses()).map(Class::getSimpleName).toList());
        System.out.println(new Sq(2).hashCode() + " " + new Circ(1.5, true).hashCode());
        try { Integer.class.getMethod("parseInt", String.class).invoke(null, "zz"); }
        catch (java.lang.reflect.InvocationTargetException e) { System.out.println("ite " + e.getCause().getClass().getSimpleName()); }
        try { String.class.getMethod("nope"); } catch (NoSuchMethodException e) { System.out.println(e.getMessage()); }
        try { System.out.println(new long[Integer.MAX_VALUE].length); } catch (OutOfMemoryError e) { System.out.println("OOM"); }
        var o = new Object();
        System.out.println(o.toString().equals(o.getClass().getName() + "@" + Integer.toHexString(o.hashCode())) + " " + (o.hashCode() == System.identityHashCode(o)) + " " + new int[0].toString().startsWith("[I@"));
        System.out.println(Runtime.getRuntime().availableProcessors() > 0);

        // a negative number from a collection is an Integer
        var q = new ArrayBlockingQueue<Integer>(1);
        q.put(-1);
        int v = q.take();
        System.out.println(v);

        try (var ex = Executors.newVirtualThreadPerTaskExecutor()) { System.out.println(ex.submit(() -> Thread.currentThread().isVirtual()).get()); }
        var t = new Thread(() -> { try { Thread.sleep(10000); } catch (InterruptedException e) { System.out.println(e.getMessage()); } });
        t.start(); t.interrupt(); t.join();
        var timer = new Timer();
        var box = new SynchronousQueue<String>();
        timer.schedule(new TimerTask() { public void run() { box.offer("tick"); } }, 10);
        System.out.println(box.poll(2, TimeUnit.SECONDS));
        timer.cancel();   // wakes the thread of the timer, through a Cleaner: the program ends

        Iterable<Runnable> loader = ServiceLoader.load(Runnable.class, JvmCompareTest.class.getClassLoader());   // passed on as an Iterable
        System.out.println(loader.iterator() != null && !loader.iterator().hasNext());

        // JDK classes with their static initializers: text and time formatting
        System.out.println(new DecimalFormat("#,##0.00").format(1234567.891) + " " + NumberFormat.getPercentInstance(Locale.US).format(0.25));
        System.out.println(MessageFormat.format("{0} has {1,number,integer} files", "x", 3.7));
        System.out.println(DateTimeFormatter());
        System.out.println(BigDecimal.ONE.divide(BigDecimal.valueOf(3), MathContext.DECIMAL64) + " " + UUID.nameUUIDFromBytes("x".getBytes()));
    }

    static String DateTimeFormatter() {
        return java.time.format.DateTimeFormatter.ofPattern("dd MMMM yyyy EEE HH:mm").format(LocalDateTime.of(2024, 3, 5, 7, 8));
    }
}
