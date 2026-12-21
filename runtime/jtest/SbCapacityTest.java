/** StringBuilder.capacity() and StringBuffer.capacity() grow as in the JDK. */
public class SbCapacityTest {
    public static void main(String[] args) {
        StringBuilder a = new StringBuilder();
        System.out.println("new " + a.capacity());
        for (int i = 0; i < 40; i++) { a.append('x'); if (i == 15 || i == 16 || i == 34 || i == 35 || i == 39) System.out.println("len " + a.length() + " cap " + a.capacity()); }
        System.out.println("str " + new StringBuilder("hello").capacity());
        System.out.println("seq " + new StringBuilder((CharSequence) "hello world").capacity());
        System.out.println("int " + new StringBuilder(5).capacity());
        StringBuilder b = new StringBuilder(5);
        b.append("abcdefgh");
        System.out.println("grown " + b.capacity());
        b.ensureCapacity(100);
        System.out.println("ensure " + b.capacity());
        b.ensureCapacity(10);
        System.out.println("ensure smaller " + b.capacity());
        b.trimToSize();
        System.out.println("trim " + b.capacity());
        b.setLength(0);
        System.out.println("empty " + b.capacity());
        b.append("é€").append(15).append(true);
        System.out.println("mixed " + b.length() + " " + b.capacity());
        StringBuffer f = new StringBuffer("abc");
        f.append("0123456789012345678");
        System.out.println("buffer " + f.length() + " " + f.capacity());
    }
}
