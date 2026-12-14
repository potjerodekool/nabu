import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Writes JsrTest.class by hand (class file version 49): methods with jsr, jsr_w, ret, wide ret and goto_w, which javac no longer produces. */
public class GenJsr {
    static final List<byte[]> cp = new ArrayList<>();
    static int add(byte[] b) { cp.add(b); return cp.size(); }
    static int utf8(String s) throws IOException { var o = new ByteArrayOutputStream(); var d = new DataOutputStream(o); d.writeByte(1); d.writeUTF(s); return add(o.toByteArray()); }
    static int ref(int tag, int a, int b) throws IOException { var o = new ByteArrayOutputStream(); var d = new DataOutputStream(o); d.writeByte(tag); d.writeShort(a); d.writeShort(b); return add(o.toByteArray()); }
    static int cls(String n) throws IOException { return ref7(utf8(n)); }
    static int ref7(int u) throws IOException { var o = new ByteArrayOutputStream(); var d = new DataOutputStream(o); d.writeByte(7); d.writeShort(u); return add(o.toByteArray()); }
    static int nat(String n, String t) throws IOException { return ref(12, utf8(n), utf8(t)); }

    static byte[] code(int stack, int locals, int... bytes) throws IOException {
        var o = new ByteArrayOutputStream(); var d = new DataOutputStream(o);
        d.writeShort(stack); d.writeShort(locals); d.writeInt(bytes.length); for (int b : bytes) d.writeByte(b);
        d.writeShort(0); d.writeShort(0);
        return o.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        int thisC = cls("JsrTest"), objC = cls("java/lang/Object"), sysC = cls("java/lang/System"), psC = cls("java/io/PrintStream");
        int out = ref(9, sysC, nat("out", "Ljava/io/PrintStream;"));
        int println = ref(10, psC, nat("println", "(I)V"));
        int self = thisC;
        int codeAttr = utf8("Code");
        int fName = utf8("f"), gName = utf8("g"), hName = utf8("h"), kName = utf8("k"), mainName = utf8("main"), iiDesc = utf8("(I)I"), mainDesc = utf8("([Ljava/lang/String;)V");
        int fRef = ref(10, self, nat("f", "(I)I")), gRef = ref(10, self, nat("g", "(I)I")), hRef = ref(10, self, nat("h", "(I)I")), kRef = ref(10, self, nat("k", "(I)I"));
        // f(x): int y = x; jsr S; return y;   S: astore_2; y += 10; ret 2          => x + 10
        byte[] f = code(2, 3,
            0x1a, 0x3c,               // 0: iload_0 ; istore_1
            0xa8, 0x00, 0x07,         // 2: jsr +7 -> 9
            0x1b, 0xac,               // 5: iload_1 ; ireturn
            0x00,                     // 7: nop (unreachable)
            0x00,                     // 8: nop
            0x4d,                     // 9: astore_2
            0x84, 0x01, 0x0a,         // 10: iinc 1 10
            0xa9, 0x02);              // 13: ret 2
        // g(x): two calls of a subroutine from two places: y = x; jsr S; jsr S; return y;   S: astore_2; y *= 2; ret 2 => x * 4
        byte[] g = code(2, 3,
            0x1a, 0x3c,               // 0
            0xa8, 0x00, 0x0a,         // 2: jsr +10 -> 12
            0xa8, 0x00, 0x07,         // 5: jsr +7 -> 12
            0x1b, 0xac,               // 8: iload_1 ; ireturn
            0x00, 0x00,               // 10, 11
            0x4d,                     // 12: astore_2
            0x1b, 0x05, 0x68, 0x3c,   // 13: iload_1 ; iconst_2 ; imul ; istore_1
            0xa9, 0x02);              // 17: ret 2
        // h(x): jsr_w, goto_w over a dead instruction and a wide ret:  y = x; jsr_w S; goto_w L; nop; L: return y;  S: astore_3; y += 100; wide ret 3
        byte[] h = code(2, 4,
            0x1a, 0x3c,                       // 0,1
            0xc9, 0x00, 0x00, 0x00, 0x0d,     // 2: jsr_w +13 -> 15
            0xc8, 0x00, 0x00, 0x00, 0x06,     // 7: goto_w +6 -> 13
            0x00,                             // 12: nop (skipped)
            0x1b, 0xac,                       // 13: iload_1 ; ireturn
            0x4e,                             // 15: astore_3
            0x84, 0x01, 0x64,                 // 16: iinc 1 100
            0xc4, 0xa9, 0x00, 0x03);          // 19: wide ret 3
        // k(x): goto_w alone (the JIT compiles it): return x + 1 after a goto_w over a dead nop
        byte[] k = code(2, 1,
            0x1a,                             // 0: iload_0
            0xc8, 0x00, 0x00, 0x00, 0x06,     // 1: goto_w +6 -> 7
            0x00,                             // 6: nop (skipped)
            0x04, 0x60, 0xac);                // 7: iconst_1 ; iadd ; ireturn
        byte[] main = code(3, 1,
            0xb2, out >> 8, out & 255, 0x10, 5, 0xb8, fRef >> 8, fRef & 255, 0xb6, println >> 8, println & 255,
            0xb2, out >> 8, out & 255, 0x10, 5, 0xb8, gRef >> 8, gRef & 255, 0xb6, println >> 8, println & 255,
            0xb2, out >> 8, out & 255, 0x10, 5, 0xb8, hRef >> 8, hRef & 255, 0xb6, println >> 8, println & 255,
            0xb2, out >> 8, out & 255, 0x10, 5, 0xb8, kRef >> 8, kRef & 255, 0xb6, println >> 8, println & 255,
            0xb1);
        var o = new ByteArrayOutputStream(); var d = new DataOutputStream(o);
        d.writeInt(0xCAFEBABE); d.writeShort(0); d.writeShort(49);
        d.writeShort(cp.size() + 1); for (byte[] b : cp) d.write(b);
        d.writeShort(0x21); d.writeShort(thisC); d.writeShort(objC); d.writeShort(0); d.writeShort(0);
        d.writeShort(5);
        int[] names = { fName, gName, hName, kName, mainName }; int[] descs = { iiDesc, iiDesc, iiDesc, iiDesc, mainDesc }; byte[][] codes = { f, g, h, k, main };
        for (int i = 0; i < 5; i++) {
            d.writeShort(i == 3 ? 0x9 : 0x9); d.writeShort(names[i]); d.writeShort(descs[i]);
            d.writeShort(1); d.writeShort(codeAttr); d.writeInt(codes[i].length); d.write(codes[i]);
        }
        d.writeShort(0);
        Files.write(Path.of(args[0], "JsrTest.class"), o.toByteArray());
    }
}
