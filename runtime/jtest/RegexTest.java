import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** java.util.regex through the JDK's own bytecode: the same output as the JVM. */
public class RegexTest {
    public static void main(String[] args) {
        System.out.println(Pattern.matches("a+b", "aaab") + "|" + Pattern.matches("a+b", "aaa"));
        Matcher m = Pattern.compile("(\\w+)@(\\w+)\\.com").matcher("mail bob@example.com and amy@test.com now");
        while (m.find()) {
            System.out.println(m.group(1) + "|" + m.group(2) + "|" + m.start() + "|" + m.end());
        }
        System.out.println("a1b22c333".replaceAll("[0-9]+", "#"));
        System.out.println("2026-12-13".replaceAll("(\\d+)-(\\d+)-(\\d+)", "$3/$2/$1"));
        System.out.println(String.join("|", "one, two;three  four".split("[,; ]+")));
        System.out.println(Pattern.compile("hello", Pattern.CASE_INSENSITIVE).matcher("Say HeLLo").find());
        System.out.println(Pattern.compile("^(cat|dog)s?$").matcher("dogs").matches());
        Matcher named = Pattern.compile("(?<year>\\d{4})-(?<month>\\d{2})").matcher("on 2026-12");
        if (named.find()) System.out.println(named.group("year") + "/" + named.group("month"));
        System.out.println("x".matches("[a-c]") + "|" + "b".matches("[a-c]") + "|" + "a.b".matches("a\\.b"));
    }
}
