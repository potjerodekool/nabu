import java.text.*;
import java.util.*;
public class LocaleDataTest {
    public static void main(String[] a) throws Exception {
        String x = "ab", y = "a" + "b"; String e = ""; String z = new String("ab").intern();
        System.out.println((x == y) + " " + (x == z) + " " + (e == "".substring(0)) + " " + (new String("ab") == x));
        System.out.println(Currency.getInstance("USD").getSymbol(Locale.US) + " " + Currency.getInstance("EUR").getSymbol(Locale.US));
        System.out.println(Locale.US.getDisplayCountry(Locale.US) + " " + Locale.US.getDisplayLanguage(Locale.US));
        System.out.println(DecimalFormatSymbols.getInstance(Locale.US).getCurrencySymbol() + " " + ((DecimalFormat) NumberFormat.getCurrencyInstance(Locale.US)).toPattern());
        System.out.println(NumberFormat.getCurrencyInstance(Locale.US).format(1234.5) + " " + NumberFormat.getPercentInstance(Locale.US).format(0.256) + " " + NumberFormat.getCurrencyInstance(Locale.US).format(-3));
        System.out.println(DateFormatSymbols.getInstance(Locale.US).getMonths()[0] + " " + DateFormatSymbols.getInstance(Locale.US).getShortWeekdays()[2]);
    }
}
