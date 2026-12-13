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
                b.return_();
            }));
        Files.write(Path.of(args[0], "CondyTest.class"), bytes);
    }
}
