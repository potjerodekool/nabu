import java.text.*;
import java.util.*;
public class DecimalFormatTest {
    public static void main(String[] a) throws Exception {
        System.out.println(Double.doubleToLongBits(2.5) + " " + Double.longBitsToDouble(4612811918334230528L) + " " + Float.floatToIntBits(1.5f) + " " + Float.intBitsToFloat(1069547520) + " " + Double.doubleToLongBits(Double.NaN) + " " + Math.getExponent(1024.0) + " " + Math.ulp(1.0) + " " + Math.nextUp(1.0));
        System.out.println(new DecimalFormat("#,##0.00").format(1234567.891));
        System.out.println(new DecimalFormat("0.###").format(3.14159));
        System.out.println(new DecimalFormat("000").format(7));
        System.out.println(new DecimalFormat("#.#%").format(0.256));
        System.out.println(NumberFormat.getInstance(Locale.US).format(9876543.21));
        System.out.println(new DecimalFormat("0.00").parse("12.50"));
        System.out.println(new DecimalFormat("0.00E0").format(12345.678) + " " + new DecimalFormat("#,##0.00;(#,##0.00)").format(-1234.5) + " " + new DecimalFormat("$#,##0.00").format(0.5));
        System.out.println(NumberFormat.getPercentInstance(Locale.US).format(0.25) + " " + NumberFormat.getIntegerInstance().format(2.5) + " " + NumberFormat.getInstance().format(1e7));
        DecimalFormat d = new DecimalFormat("#,##0.00"); System.out.println(d.toPattern() + " " + d.format(new java.math.BigDecimal("12345.678")) + " " + d.format(-0.001) + " " + d.format(Long.MAX_VALUE));
        System.out.println(new DecimalFormat("0.0").format(0.05) + " " + new DecimalFormat("0.0").format(0.15) + " " + new DecimalFormat("0.0").format(0.25));
    }
}
