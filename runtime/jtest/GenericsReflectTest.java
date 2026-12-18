import java.lang.reflect.*;
import java.util.*;

/** Generic signatures through reflection (the signature parser of the JDK), run hot so that the methods get compiled. */
public class GenericsReflectTest {
    static class Box<T extends Comparable<T>, U> { List<T> items; Map<String, U[]> map; T get(U u) { return null; } }
    static class Sub extends Box<String, Integer> implements Comparable<Sub> { public int compareTo(Sub o) { return 0; } }
    interface Handler<E extends Exception> { void handle(E e) throws E; }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 30; i++) {
            TypeVariable<?>[] tv = Box.class.getTypeParameters();
            if (i == 0 || i == 29) {
                System.out.println("params " + tv.length + " " + tv[0].getName() + " " + tv[1].getName());
                System.out.println("bounds " + Arrays.toString(tv[0].getBounds()));
                System.out.println("super " + Sub.class.getGenericSuperclass());
                System.out.println("ifaces " + Arrays.toString(Sub.class.getGenericInterfaces()));
                System.out.println("field " + Box.class.getDeclaredField("items").getGenericType());
                System.out.println("field2 " + Box.class.getDeclaredField("map").getGenericType());
                Method g = Box.class.getDeclaredMethod("get", Object.class);
                System.out.println("method " + g.getGenericReturnType() + " " + Arrays.toString(g.getGenericParameterTypes()));
                System.out.println("handler " + Arrays.toString(Handler.class.getTypeParameters()[0].getBounds()));
            }
        }
    }
}
