import java.util.*;

/** toString, equals and hashCode of the wrappers of java.util.Collections, called through an interface. */
public class WrappersTest {
    static final Object lock = new Object();
    static int counter;

    public static void main(String[] args) {
        List<String> sync = Collections.synchronizedList(new ArrayList<>(List.of("a", "b")));
        System.out.println("sync list: " + sync.toString());
        List<String> unmod = Collections.unmodifiableList(new ArrayList<>(List.of("q")));
        System.out.println("unmodifiable list: " + unmod.toString());
        Collection<String> col = Collections.unmodifiableCollection(new ArrayList<>(List.of("z")));
        System.out.println("unmodifiable collection: " + col.toString());
        Set<String> set = Collections.unmodifiableSet(new TreeSet<>(List.of("x", "y")));
        System.out.println("unmodifiable set: " + set.toString());
        Map<String, Integer> map = Collections.synchronizedMap(new TreeMap<>(Map.of("k", 1, "j", 2)));
        System.out.println("sync map: " + map.toString());
        Map<String, Integer> um = Collections.unmodifiableMap(new TreeMap<>(Map.of("k", 1)));
        System.out.println("unmodifiable map: " + um.toString());
        synchronized (lock) { counter++; }
        System.out.println("equals: " + sync.equals(List.of("a", "b")) + " " + unmod.hashCode() + " " + Objects.toString(unmod));
        System.out.println("empty: " + Collections.emptyList().toString() + " " + Collections.singletonList(7).toString());
    }
}
