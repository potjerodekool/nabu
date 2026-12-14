import java.lang.ref.*;
import java.util.*;

/** Soft, weak and phantom references hold their referent (nothing is collected out from under them here), until cleared. */
public class ReferencesTest {
    public static void main(String[] args) {
        Object o = new Object();
        SoftReference<Object> soft = new SoftReference<>(o);
        WeakReference<Object> weak = new WeakReference<>(o);
        System.out.println((soft.get() == o) + " " + (weak.get() == o) + " " + soft.refersTo(o) + " " + weak.refersTo(null));
        soft.clear();
        System.out.println(soft.get() + " " + (weak.get() == o));
        String s = "cached";
        Map<String, SoftReference<String>> cache = new HashMap<>();
        cache.put("k", new SoftReference<>(s));
        SoftReference<String> hit = cache.get("k");
        System.out.println(hit != null && hit.get() != null ? hit.get() : "miss");
        ReferenceQueue<Object> q = new ReferenceQueue<>();
        WeakReference<Object> queued = new WeakReference<>(new Object(), q);
        System.out.println(queued.getClass().getSimpleName() + " " + (q.poll() == null));
        WeakHashMap<Object, String> wm = new WeakHashMap<>();
        Object key = new Object();
        wm.put(key, "v");
        System.out.println(wm.get(key) + " " + wm.size());
    }
}
