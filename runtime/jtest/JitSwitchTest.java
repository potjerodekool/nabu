/** Compiled code: a switch with values on the stack below the key, and multianewarray. */
public class JitSwitchTest {
    static int sum(int a, int k) {
        return a + switch (k) { case 1 -> 10; case 2 -> 20; case 7 -> 70; default -> -1; };
    }
    static String label(String p, int k) {
        return p + switch (k) { case 0 -> "zero"; case 100 -> "hundred"; case 1000 -> "thousand"; default -> "other"; };
    }
    static long wide(long base, int k) {
        return base * 2 + switch (k) { case 1 -> 5L; case 2 -> 6L; default -> 0L; };
    }
    static int grid(int w, int h) {
        int[][] g = new int[w][h];
        for (int i = 0; i < w; i++) for (int j = 0; j < h; j++) g[i][j] = i * j;
        return g[w - 1][h - 1] + g.length * 100 + g[0].length;
    }
    static int cube(int n) {
        String[][][] c = new String[n][n][2];
        c[n - 1][n - 1][1] = "x";
        return c.length + c[0].length + c[0][0].length + (c[n - 1][n - 1][1] != null ? 1 : 0);
    }
    static int partial(int n) {
        int[][] p = new int[n][];
        return p.length + (p[0] == null ? 1 : 0);
    }
    public static void main(String[] args) {
        long total = 0;
        for (int i = 0; i < 30; i++) {
            total += sum(i, i % 8) + wide(i, i % 3) + grid(3 + i % 3, 4) + cube(2 + i % 2) + partial(2);
            if (i % 10 == 0) System.out.println(label("n=", i * 100 % 1100));
        }
        System.out.println(total);
        System.out.println(sum(5, 7) + " " + sum(5, 3) + " " + wide(4, 2) + " " + grid(3, 4) + " " + cube(3));
    }
}
