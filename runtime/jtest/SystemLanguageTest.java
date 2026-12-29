/* String.format without a Locale writes numbers in the language of the system, as the JVM does. Run with LC_ALL=nl_NL.UTF-8. */
public class SystemLanguageTest {
    public static void main(String[] args) {
        System.out.println(System.getProperty("user.language") + " " + System.getProperty("user.country"));
        System.out.println(String.format("%,.2f", 1234567.5));
    }
}
