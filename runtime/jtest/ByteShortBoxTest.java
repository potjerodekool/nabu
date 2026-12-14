import java.util.*;
public class ByteShortBoxTest {
    public static void main(String[] a) throws Exception {
        byte b = (byte) 0xAB; short s = (short) -5; long l = -255L; Object ob = b, os = s, ol = l, oi = -7, oc = 'x';
        System.out.println(String.format("%02x %02X %x %x %d %d %d", b, b, s, -7, b, s, l));
        System.out.println(ob.getClass().getSimpleName() + " " + os.getClass().getSimpleName() + " " + "-" + " " + oi.getClass().getSimpleName() + " " + oc.getClass().getSimpleName());
        System.out.println(ob + " " + os + " " + ol + " " + ob.equals((byte) 0xAB) + " " + ((Byte) ob).intValue() + " " + ((Number) os).byteValue() + " " + ((Number) ob).intValue() + " " + ((Number) os).doubleValue());
        System.out.println(Byte.toUnsignedInt(b) + " " + Integer.toHexString(b) + " " + Byte.valueOf(b).hashCode() + " " + Short.valueOf(s).hashCode());
        System.out.println((ob instanceof Byte) + " " + (ob instanceof Number) + " " + (ob instanceof Integer) + " " + (os instanceof Short) + " " + (oi instanceof Byte));
        List<Byte> lb = new ArrayList<>(); lb.add((byte) 1); lb.add((byte) -2); lb.add(b); Collections.sort(lb); System.out.println(lb + " " + lb.contains((byte) -2) + " " + lb.indexOf(b));
        Map<Short, String> m = new HashMap<>(); m.put((short) 7, "x"); m.put(s, "y"); System.out.println(m.get((short) 7) + m.get(s) + m.get((short) 9) + " " + m.size());
        byte sum = 0; for (Byte x : lb) sum += x; System.out.println(sum);
        StringBuilder sb = new StringBuilder(); for (byte x : new byte[] {-1, 0, 127, -128}) sb.append(String.format("%02x", x)); System.out.println(sb + " " + Byte.compare(b, (byte) 1) + " " + Short.compare(s, (short) 3) + " " + Byte.valueOf(b).compareTo((byte) 5));
        Object[] arr = {b, s, 1, 'c', true}; for (Object o : arr) System.out.print(o.getClass().getSimpleName() + ":" + o + " "); System.out.println();
        System.out.println(Objects.equals(b, (byte) 0xAB) + " " + Objects.hash(b, s) + " " + Arrays.asList(b, s) + " " + Byte.valueOf(b).byteValue() + " " + Short.valueOf(s).shortValue() + " " + (b == ((Byte) ob)));
    }
}
