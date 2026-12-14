import java.util.*;
public class ArrayClassTest {
    public static void main(String[] a) throws Exception {
        int[] i = new int[2]; String[] s = new String[2]; Object[] o = new Object[1]; int[][] m = new int[2][3]; String[][] ss = new String[1][1]; Integer[] bx = {1,2};
        System.out.println(i.getClass().getName() + " " + s.getClass().getName() + " " + o.getClass().getName() + " " + m.getClass().getName() + " " + ss.getClass().getName());
        System.out.println(m[0].getClass().getName() + " " + ss[0].getClass().getSimpleName() + " " + s.getClass().getSimpleName());
        System.out.println((s instanceof Object[]) + " " + ((Object) s instanceof String[]) + " " + ((Object) o instanceof String[]) + " " + ((Object) i instanceof Object[]) + " " + ((Object) m instanceof Object[]) + " " + ((Object) bx instanceof Number[]));
        System.out.println(s.getClass().isArray() + " " + s.getClass().getComponentType() + " " + i.getClass().getComponentType() + " " + (s.getClass() == String[].class) + " " + (i.getClass() == int[].class));
        System.out.println(java.lang.reflect.Array.newInstance(String.class, 3).getClass().getName() + " " + java.lang.reflect.Array.newInstance(int.class, 3).getClass().getName());
        System.out.println(Arrays.deepToString(new Object[]{1, "x", new int[]{1,2}, new String[]{"a","b"}, new int[][]{{1},{2,3}}}));
        System.out.println(Arrays.toString(Arrays.copyOf(s, 3)) + " " + Arrays.copyOf(s, 3).getClass().getName() + " " + Arrays.copyOf(i, 3).getClass().getName());
        Object c = s.clone(); System.out.println(c.getClass().getName());
        List<String> l = new ArrayList<>(List.of("p","q")); System.out.println(l.toArray(new String[0]).getClass().getName() + " " + l.toArray().getClass().getName());
        Object[] st = new String[1];
        try { st[0] = 1; System.out.println("no ASE"); } catch (ArrayStoreException e) { System.out.println("ASE " + e.getMessage()); }
        System.out.println("abc".toCharArray().getClass().getName() + " " + "abc".getBytes().getClass().getName());
    }
}
