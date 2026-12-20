import java.util.*;
import java.util.stream.*;
public class StackWalkerTest {
    static StackWalker W = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    static class Inner { static void deep() {
        System.out.println((Object) W.walk(s -> s.map(StackWalker.StackFrame::getMethodName).collect(Collectors.joining(","))));
        System.out.println((Object) W.walk(s -> s.map(f -> f.getClassName() + "." + f.getMethodName() + ":" + f.getLineNumber()).toList()));
        System.out.println((Object) W.walk(s -> s.findFirst().map(f -> f.getFileName() + " " + f.getDeclaringClass().getSimpleName() + " " + f.toStackTraceElement().getMethodName()).get()));
        System.out.println((Object) W.walk(Stream::count));
        System.out.println(W.getCallerClass().getSimpleName());
        W.forEach(f -> System.out.println("each " + f));
    } }
    static void mid() { Inner.deep(); }
    public static void main(String[] args) {
        mid();
        Runnable r = () -> System.out.println((Object) StackWalker.getInstance().walk(s -> s.map(f -> f.getClassName().startsWith("StackWalkerTest") ? f.getMethodName() : "?").limit(2).toList()));
        r.run();
        System.out.println((Object) StackWalker.getInstance().walk(s -> s.map(f -> f.getMethodName()).filter(x -> x.equals("main")).findFirst().orElse("-")));
    }
}
