import java.lang.classfile.ClassFile;
import java.lang.constant.*;
import java.lang.invoke.MethodHandleInfo;
import java.nio.file.*;

/** Writes CondyTest.class: a class whose constants are dynamic (ldc of a CONSTANT_Dynamic), which javac does not produce here. Needs JDK 24 or later. */
public class GenCondy {
    public static void main(String[] args) throws Exception {
        ClassDesc self = ClassDesc.of("CondyTest");
        ClassDesc printStream = ClassDesc.of("java.io.PrintStream");
        ClassDesc system = ClassDesc.of("java.lang.System");
        DynamicConstantDesc<Object> nul = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_NULL_CONSTANT, "_", ConstantDescs.CD_Object);
        DynamicConstantDesc<Object> prim = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_PRIMITIVE_CLASS, "I", ConstantDescs.CD_Class);
        DynamicConstantDesc<Object> maxInt = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_GET_STATIC_FINAL, "MAX_VALUE", ConstantDescs.CD_int, ConstantDescs.CD_Integer);
        DynamicConstantDesc<Object> unit = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_ENUM_CONSTANT, "SECONDS", ClassDesc.of("java.util.concurrent.TimeUnit"));
        DynamicConstantDesc<Object> hex = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_INVOKE, "_", ConstantDescs.CD_String,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, ConstantDescs.CD_Integer, "toHexString", MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_int)), 255);
        // a dynamic constant that is the argument of another one: Integer.toHexString(Integer.MAX_VALUE)
        DynamicConstantDesc<Object> hexMax = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_INVOKE, "_", ConstantDescs.CD_String,
                MethodHandleDesc.ofMethod(DirectMethodHandleDesc.Kind.STATIC, ConstantDescs.CD_Integer, "toHexString", MethodTypeDesc.of(ConstantDescs.CD_String, ConstantDescs.CD_int)), maxInt);
        // ConstantBootstraps.explicitCast: (byte) 300, (short) 70000, (long) 5, (double) 3
        DynamicConstantDesc<Object> toByte = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_byte, 300);
        DynamicConstantDesc<Object> toShort = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_short, 70000);
        DynamicConstantDesc<Object> toLong = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_long, 5);
        DynamicConstantDesc<Object> toDouble = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_double, 3);
        // explicitCast of a long, a double and a float argument: (int) 5000000000L, (long) 2.9, (int) 7.5f, (double) 1.5f
        DynamicConstantDesc<Object> longToInt = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_int, 5000000000L);
        DynamicConstantDesc<Object> doubleToLong = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_long, 2.9);
        DynamicConstantDesc<Object> floatToInt = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_int, 7.5f);
        DynamicConstantDesc<Object> floatToDouble = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_EXPLICIT_CAST, "_", ConstantDescs.CD_double, 1.5f);
        // ConstantBootstraps.fieldVarHandle: a VarHandle of the field n of CondyBox
        ClassDesc box = ClassDesc.of("CondyBox");
        DynamicConstantDesc<Object> nHandle = DynamicConstantDesc.ofNamed(ConstantDescs.BSM_VARHANDLE_FIELD, "n", ConstantDescs.CD_VarHandle, box, ConstantDescs.CD_int);
        byte[] boxBytes = ClassFile.of().build(box, cb -> cb
            .withFlags(ClassFile.ACC_PUBLIC)
            .withField("n", ConstantDescs.CD_int, ClassFile.ACC_PUBLIC)
            .withMethodBody("<init>", MethodTypeDesc.of(ConstantDescs.CD_void), ClassFile.ACC_PUBLIC, b -> b
                .aload(0).invokespecial(ConstantDescs.CD_Object, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void))
                .aload(0).bipush(4).putfield(box, "n", ConstantDescs.CD_int).return_()));
        Files.write(Path.of(args[0], "CondyBox.class"), boxBytes);
        byte[] bytes = ClassFile.of().build(self, cb -> cb
            .withFlags(ClassFile.ACC_PUBLIC)
            .withMethodBody("main", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_String.arrayType()), ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC, b -> {
                MethodTypeDesc printObj = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_Object);
                MethodTypeDesc printInt = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int);
                b.getstatic(system, "out", printStream).ldc(nul).invokevirtual(printStream, "println", printObj);
                b.getstatic(system, "out", printStream).ldc(prim).invokevirtual(printStream, "println", printObj);
                b.getstatic(system, "out", printStream).ldc(maxInt).invokevirtual(printStream, "println", printInt);
                b.getstatic(system, "out", printStream).ldc(unit).invokevirtual(printStream, "println", printObj);
                b.getstatic(system, "out", printStream).ldc(hex).invokevirtual(printStream, "println", printObj);
                b.getstatic(system, "out", printStream).ldc(hexMax).invokevirtual(printStream, "println", printObj);
                b.getstatic(system, "out", printStream).ldc(toByte).invokevirtual(printStream, "println", printInt);
                b.getstatic(system, "out", printStream).ldc(toShort).invokevirtual(printStream, "println", printInt);
                b.getstatic(system, "out", printStream).ldc(toLong).invokevirtual(printStream, "println", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_long));
                b.getstatic(system, "out", printStream).ldc(toDouble).invokevirtual(printStream, "println", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_double));
                b.getstatic(system, "out", printStream).ldc(longToInt).invokevirtual(printStream, "println", printInt);
                b.getstatic(system, "out", printStream).ldc(doubleToLong).invokevirtual(printStream, "println", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_long));
                b.getstatic(system, "out", printStream).ldc(floatToInt).invokevirtual(printStream, "println", printInt);
                b.getstatic(system, "out", printStream).ldc(floatToDouble).invokevirtual(printStream, "println", MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_double));
                ClassDesc vh = ConstantDescs.CD_VarHandle;
                b.new_(box).dup().invokespecial(box, "<init>", MethodTypeDesc.of(ConstantDescs.CD_void)).astore(1);
                b.getstatic(system, "out", printStream).ldc(nHandle).aload(1).invokevirtual(vh, "get", MethodTypeDesc.of(ConstantDescs.CD_int, box)).invokevirtual(printStream, "println", printInt);
                b.ldc(nHandle).aload(1).bipush(9).invokevirtual(vh, "set", MethodTypeDesc.of(ConstantDescs.CD_void, box, ConstantDescs.CD_int));
                b.getstatic(system, "out", printStream).aload(1).getfield(box, "n", ConstantDescs.CD_int).invokevirtual(printStream, "println", printInt);
                b.return_();
            }));
        Files.write(Path.of(args[0], "CondyTest.class"), bytes);
    }
}
