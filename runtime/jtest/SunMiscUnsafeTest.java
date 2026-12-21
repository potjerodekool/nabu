import java.lang.reflect.Field;

/** sun.misc.Unsafe by the usual idiom (the field theUnsafe): memory, fields and arrays. */
public class SunMiscUnsafeTest {
    static class Box { int i = 5; long l = 7; Object o = "x"; static int s = 9; volatile int v; }

    @SuppressWarnings("restriction")
    public static void main(String[] args) throws Exception {
        Field f = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe u = (sun.misc.Unsafe) f.get(null);
        System.out.println("got " + (u != null));
        Box b = new Box();
        long io = u.objectFieldOffset(Box.class.getDeclaredField("i"));
        long lo = u.objectFieldOffset(Box.class.getDeclaredField("l"));
        long oo = u.objectFieldOffset(Box.class.getDeclaredField("o"));
        long vo = u.objectFieldOffset(Box.class.getDeclaredField("v"));
        System.out.println("int " + u.getInt(b, io) + " long " + u.getLong(b, lo) + " obj " + u.getObject(b, oo));
        u.putInt(b, io, 11); u.putLong(b, lo, 1L << 40); u.putObject(b, oo, "y");
        System.out.println("put " + b.i + " " + b.l + " " + b.o);
        System.out.println("cas " + u.compareAndSwapInt(b, io, 11, 12) + " " + u.compareAndSwapInt(b, io, 11, 13) + " " + b.i);
        System.out.println("casLong " + u.compareAndSwapLong(b, lo, 1L << 40, 3) + " " + b.l);
        System.out.println("casObj " + u.compareAndSwapObject(b, oo, "y", "z") + " " + u.compareAndSwapObject(b, oo, "q", "r") + " " + b.o);
        System.out.println("add " + u.getAndAddInt(b, io, 5) + " " + b.i + " " + u.getAndSetInt(b, io, 1) + " " + b.i);
        u.putIntVolatile(b, vo, 4);
        System.out.println("vol " + u.getIntVolatile(b, vo) + " " + b.v);
        Object st = Box.class;
        long so = u.staticFieldOffset(Box.class.getDeclaredField("s"));
        Object sb = u.staticFieldBase(Box.class.getDeclaredField("s"));
        System.out.println("static " + u.getInt(sb, so));
        int[] arr = new int[4];
        long base = u.arrayBaseOffset(int[].class), scale = u.arrayIndexScale(int[].class);
        u.putInt(arr, base + 2 * scale, 42);
        System.out.println("array " + arr[2] + " " + u.getInt(arr, base + 2 * scale) + " scale " + scale);
        Object[] oa = new Object[2];
        u.putObject(oa, u.arrayBaseOffset(Object[].class) + u.arrayIndexScale(Object[].class), "e");
        System.out.println("objarray " + oa[1]);
        long mem = u.allocateMemory(16);
        u.putLong(mem, 123456789L); u.putByte(mem + 8, (byte) 7); u.putInt(mem + 12, -1);
        System.out.println("mem " + u.getLong(mem) + " " + u.getByte(mem + 8) + " " + u.getInt(mem + 12));
        u.setMemory(mem, 16, (byte) 0);
        System.out.println("zero " + u.getLong(mem));
        mem = u.reallocateMemory(mem, 32);
        u.freeMemory(mem);
        Box c = (Box) u.allocateInstance(Box.class);
        System.out.println("allocateInstance " + c.i + " " + c.o);
        System.out.println("pagesize " + (u.pageSize() > 0) + " addrsize " + u.addressSize());
        u.fullFence(); u.loadFence(); u.storeFence();
        try { u.throwException(new java.io.IOException("sneaky")); } catch (Exception e) { System.out.println("throw " + e); }
    }
}
