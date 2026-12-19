import java.util.*;
import java.text.NumberFormat;
import java.text.*;
import java.time.*;
import java.time.format.*;
public class LocaleTest {
    public static void main(String[] args) {
        var t = ZonedDateTime.of(2026, 7, 1, 12, 0, 0, 0, ZoneId.of("Europe/Amsterdam"));
        System.out.println(t + " " + t.withZoneSameInstant(ZoneId.of("Asia/Tokyo")));
        System.out.println(ZoneId.of("America/New_York").getRules().getOffset(Instant.EPOCH));
        System.out.println(java.util.TimeZone.getTimeZone("Europe/London").getRawOffset());
        for (var l : new Locale[] {Locale.FRANCE, Locale.GERMANY, Locale.of("nl", "NL"), Locale.JAPAN}) {
            System.out.println(NumberFormat.getNumberInstance(l).format(1234567.891));
            System.out.println(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", l).format(LocalDate.of(2026, 3, 5)));
            System.out.println(String.format(l, "%,.2f %tB", 12345.6, LocalDate.of(2026, 3, 5)));
        }
        System.out.printf(Locale.FRANCE, "%.3f %d %,d %s%n", 2.5, 1234567, 1234567, 1.5);
        System.out.println(new Formatter(Locale.GERMANY).format("%.2f|%s", 3.5, "x"));
        Locale.setDefault(Locale.GERMANY);
        System.out.println(String.format("%.2f %,d", 1234.5, 1000000) + " " + String.format("%x %s", 255, "plain"));
        System.out.println("%.1f".formatted(2.25) + " " + NumberFormat.getPercentInstance().format(0.5) + " " + DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).format(LocalDate.of(2026, 3, 5)));
    }
}
