import java.math.*;
import java.text.*;
import java.time.*;
import java.time.format.*;
import java.time.temporal.*;
import java.util.*;

public class ApiTextTest {
    interface C { Object run() throws Exception; }
    static void t(String n, C c) {
        try { System.out.println(n + " = " + c.run()); }
        catch (Throwable e) { System.out.println(n + " ! " + e.getClass().getName() + ": " + e.getMessage()); }
    }
    public static void main(String[] args) {
        t("indent", () -> "  a\n    b\n".stripIndent() + "x\ny".indent(2) + "a\\tb".translateEscapes() + "%d-%s".formatted(3, "q"));
        t("chars", () -> "h\u00e9llo".chars().sum() + " " + "a\uD83D\uDE00b".codePoints().count() + " " + "a\uD83D\uDE00b".length() + "ABC".compareToIgnoreCase("abd") + "Ab".equalsIgnoreCase("aB") + "abc".contentEquals(new StringBuilder("abc")) + String.valueOf(new char[]{'x','y'}) + String.copyValueOf(new char[]{'1','2','3'},1,2));
        t("lines", () -> "a\r\nb\nc\rd".lines().toList() + "" + Arrays.toString("a1b22c".split("\\d+")) + Arrays.toString(",a,,b,,".split(",")) + Arrays.toString("abc".split("")) + "  x  ".strip() + "|" + "  ".isBlank());
        t("sb", () -> new StringBuilder("hello").reverse().insert(0, 1.5f).insert(2, 'x').deleteCharAt(0).replace(0, 2, "ZZ").appendCodePoint(128512).indexOf("l") + " " + new StringBuilder("ab").compareTo(new StringBuilder("b")));
        t("msg", () -> MessageFormat.format("{0} has {1,number} and {2,choice,0#none|1#one|1<many} ''q''", "Bob", 12345.678, 3));
        t("choice", () -> new ChoiceFormat("-1#neg|0#zero|0<pos").format(5));
        t("sdf", () -> { SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss EEE MMM", Locale.US); f.setTimeZone(TimeZone.getTimeZone("UTC")); Date d = new Date(1700000000000L); return f.format(d) + " | " + f.parse("2020-02-29 12:00:00 Sat Feb").getTime(); });
        t("cal", () -> { Calendar c = new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US); c.setTimeInMillis(0); c.add(Calendar.DAY_OF_MONTH, 59); return c.get(Calendar.MONTH) + " " + c.get(Calendar.DAY_OF_MONTH) + " " + c.get(Calendar.DAY_OF_WEEK) + " " + c.getActualMaximum(Calendar.DAY_OF_MONTH); });
        t("collator", () -> { String[] a = {"b","A","a","B"}; Arrays.sort(a, Collator.getInstance(Locale.US)); return Arrays.toString(a) + String.CASE_INSENSITIVE_ORDER.compare("A","a"); });
        t("breaks", () -> { BreakIterator b = BreakIterator.getWordInstance(Locale.US); b.setText("Hi there, you."); int n = 0; b.first(); while (b.next() != BreakIterator.DONE) n++; return n; });
        t("numfmt", () -> NumberFormat.getCurrencyInstance(Locale.US).format(1234.5) + NumberFormat.getPercentInstance(Locale.US).format(.257) + NumberFormat.getCompactNumberInstance(Locale.US, NumberFormat.Style.SHORT).format(1_250_000) + NumberFormat.getIntegerInstance(Locale.GERMANY).format(1234567.5) + new DecimalFormat("0.###E0").format(123456));
        t("parsenum", () -> NumberFormat.getInstance(Locale.US).parse("1,234.5xx") + " " + new ParsePosition(0));
        t("big", () -> { BigInteger a = new BigInteger("123456789012345678901234567890"), b = BigInteger.valueOf(97); return a.multiply(a) + " " + a.mod(b) + " " + a.modPow(b, BigInteger.valueOf(1000003)) + " " + a.gcd(BigInteger.valueOf(90)) + " " + b.isProbablePrime(20) + a.sqrt() + " " + a.shiftLeft(70).toString(16) + " " + a.bitLength() + a.negate().divideAndRemainder(b)[1]; });
        t("bigd", () -> { BigDecimal x = new BigDecimal("1234.5678"); return x.setScale(2, RoundingMode.HALF_EVEN) + " " + x.divide(BigDecimal.valueOf(7), MathContext.DECIMAL128) + " " + x.stripTrailingZeros().precision() + " " + new BigDecimal("1E+5").toPlainString() + " " + BigDecimal.valueOf(0.1).add(new BigDecimal(0.1)) + x.compareTo(new BigDecimal("1234.56780")) + x.equals(new BigDecimal("1234.56780")) + x.doubleValue(); });
        t("bigdiv", () -> BigDecimal.ONE.divide(BigDecimal.valueOf(3)));
        t("exact", () -> Math.addExact(Integer.MAX_VALUE, 1));
        t("mulex", () -> Math.multiplyExact(1L<<40, 1L<<40));
        t("toint", () -> Math.toIntExact(1L<<40));
        t("math", () -> Math.floorDiv(-7, 2) + " " + Math.floorMod(-7, 3) + " " + Math.round(-2.5) + " " + Math.rint(2.5) + " " + Math.ceil(-0.5) + " " + Math.pow(2, .5) + " " + Math.cbrt(27) + " " + Math.hypot(3,4) + " " + Math.log10(1000) + " " + Math.exp(1) + " " + Math.sin(1) + " " + Math.atan2(1,1) + " " + Math.signum(-3.0) + Math.ulp(1.0) + " " + Math.nextUp(1.0f) + " " + Math.multiplyHigh(1L<<62, 4) + " " + Math.abs(Integer.MIN_VALUE) + " " + Math.clamp(5L, 1, 3) + StrictMath.cos(2));
        t("intbits", () -> Integer.bitCount(255) + " " + Integer.reverse(1) + " " + Integer.highestOneBit(100) + " " + Long.numberOfTrailingZeros(8) + " " + Integer.rotateLeft(5, 30) + " " + Integer.toBinaryString(-5) + " " + Integer.toOctalString(64) + " " + Long.toHexString(-1L) + " " + Integer.toUnsignedString(-1) + " " + Integer.divideUnsigned(-1, 3) + " " + Long.compareUnsigned(-1, 1) + " " + Integer.parseInt("-ff", 16) + " " + Integer.decode("0x1F") + Integer.reverseBytes(1) + " " + Long.toString(255, 36) + Short.reverseBytes((short)1));
        t("fp", () -> (float)0.1 + " " + 1.0f/3 + " " + 100.0/0 + " " + 0.0/0 + " " + -0.0 + " " + 1e22 + " " + 1e-7 + " " + 123456789.0f + " " + Double.MIN_VALUE + " " + Float.MAX_VALUE + " " + (int)Double.NaN + " " + (long)1e300 + " " + (int)-1e20f + " " + (byte)200 + " " + (short)70000 + " " + Double.compare(0.0, -0.0) + Math.min(0.0, -0.0) + Double.toHexString(1.5) + Float.floatToIntBits(1f) + " " + 7.5 % -2 );
        t("parsefail", () -> Integer.parseInt("12a"));
        t("parsefail2", () -> Integer.parseInt(null));
        t("lpf", () -> Long.parseLong("99999999999999999999"));
        t("instant", () -> Instant.ofEpochSecond(1700000000, 123456789) + " " + Instant.parse("2020-01-01T00:00:00Z").plus(1, ChronoUnit.DAYS).toEpochMilli());
        t("dur", () -> Duration.ofSeconds(3725, 5_000_000) + " " + Duration.parse("P1DT2H").toMinutes() + " " + Period.between(LocalDate.of(2000,1,31), LocalDate.of(2000,3,1)) + " " + ChronoUnit.DAYS.between(LocalDate.of(2000,1,1), LocalDate.of(2026,12,20)));
        t("zdt", () -> { ZonedDateTime z = ZonedDateTime.of(2024,3,31,1,30,0,0, ZoneId.of("Europe/Amsterdam")); return z + " " + z.plusHours(1) + " " + z.withZoneSameInstant(ZoneId.of("Asia/Kolkata")) + " " + z.getOffset(); });
        t("dtf", () -> { LocalDateTime d = LocalDateTime.of(2026,12,20,13,5,9); return d.format(DateTimeFormatter.ofPattern("dd MMMM yyyy, EEEE h:mm a QQQ 'w'w", Locale.US)) + " " + d.format(DateTimeFormatter.ISO_WEEK_DATE) + " " + DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM).withLocale(Locale.US).format(d) + " " + DateTimeFormatter.RFC_1123_DATE_TIME.format(d.atOffset(ZoneOffset.UTC)) + " " + d.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(Locale.FRANCE)); });
        t("adj", () -> LocalDate.of(2026,12,20).with(TemporalAdjusters.nextOrSame(DayOfWeek.FRIDAY)) + " " + YearMonth.of(2024,2).lengthOfMonth() + " " + Year.isLeap(2100) + " " + MonthDay.of(2,29) + OffsetDateTime.parse("2020-01-01T10:00+02:00").toInstant() + Month.MARCH.getDisplayName(TextStyle.SHORT, Locale.US));
        t("badtime", () -> LocalDate.of(2023, 2, 29));
        t("badparse", () -> LocalDate.parse("2023-13-01"));
        t("fmtmisc", () -> String.format(Locale.US, "%,d %08.3f %-5s| %+d %x %X %o %e %c %b %10.4s|", 1234567, -3.14159, "ab", 5, -1, 255L, 8, 12345.678, 'z', null, "abcdefg") + String.join("/", new TreeSet<>(Set.of("b","a"))) + String.format(Locale.GERMANY, "%,.2f", 1234567.891));
    }
}
