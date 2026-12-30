package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import io.github.potjerodekool.nabu.backend.ir.MethodSymbols;
import io.github.potjerodekool.nabu.backend.ir.CallKind;
import io.github.potjerodekool.nabu.backend.ir.IRModule;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Redirects calls to VM-bound JDK methods to static helpers in the runtime
 * package, in JDK and library bytecode and in the IR of source classes
 * alike: resource lookups to {@code ResourceSupport}, dynamic proxies and
 * {@code Method.invoke} to {@code ProxySupport}, method lookups
 * ({@code Class.getMethod(s)}, {@code getDeclaredMethod(s)}) to
 * {@code ReflectSupport}. Class, ClassLoader, Module,
 * Proxy and Method are modelled by the C runtime, so their own methods
 * cannot run; a helper takes the receiver of an instance method as its first
 * argument instead.
 *
 * <p>The helpers themselves are not rewritten: {@code ProxySupport.invoke}
 * still reaches the C runtime's {@code Method.invoke} for other methods.
 */
final class RuntimeCalls {

    /** The package of the helpers: these classes are read from the compiler itself. */
    static final String RUNTIME_PACKAGE = "io/github/potjerodekool/nabu/compiler/backend/bytecode/runtime/";

    static final String RESOURCE_SUPPORT = RUNTIME_PACKAGE + "ResourceSupport";

    static final String PROXY_SUPPORT = RUNTIME_PACKAGE + "ProxySupport";

    static final String METHOD_HANDLE_SUPPORT = RUNTIME_PACKAGE + "MethodHandleSupport";
    static final String NET_SUPPORT = RUNTIME_PACKAGE + "NetSupport";
    static final String REFLECT_SUPPORT = RUNTIME_PACKAGE + "ReflectSupport";

    static final String SHUTDOWN_SUPPORT = RUNTIME_PACKAGE + "ShutdownSupport";

    static final String THREAD_SUPPORT = RUNTIME_PACKAGE + "ThreadSupport";

    static final String LOGGER_SUPPORT = RUNTIME_PACKAGE + "LoggerSupport";

    static final String LOADER_SUPPORT = RUNTIME_PACKAGE + "LoaderSupport";
    static final String STACK_WALK_SUPPORT = RUNTIME_PACKAGE + "StackWalkSupport";
    static final String ENV_SUPPORT = RUNTIME_PACKAGE + "EnvSupport";

    /** {@code explicitDesc}: the descriptor of the target when it differs from the call's (a JDK-internal parameter type). */
    private record Redirect(String owner, String name, String desc, boolean isStatic,
                            String targetClass, String target, String explicitDesc) {

        Redirect(final String owner, final String name, final String desc, final boolean isStatic,
                 final String targetClass, final String target) {
            this(owner, name, desc, isStatic, targetClass, target, null);
        }

        /** A redirect whose target calls the method again virtually, so a super call must not take it. */
        boolean dispatches() {
            return "java/lang/Thread".equals(owner) && !isStatic
                    && ("interrupt".equals(name) || "isInterrupted".equals(name));
        }

        String targetDesc() {
            if (explicitDesc != null) {
                return explicitDesc;
            }
            return isStatic ? desc : "(L" + owner + ";" + desc.substring(1);
        }
    }

    private static final List<Redirect> REDIRECTS = List.of(
            new Redirect("java/lang/Class", "getResourceAsStream",
                    "(Ljava/lang/String;)Ljava/io/InputStream;", false, RESOURCE_SUPPORT, "classResourceAsStream"),
            new Redirect("java/lang/Class", "getResource",
                    "(Ljava/lang/String;)Ljava/net/URL;", false, RESOURCE_SUPPORT, "classResource"),
            new Redirect("java/lang/ClassLoader", "getResourceAsStream",
                    "(Ljava/lang/String;)Ljava/io/InputStream;", false, RESOURCE_SUPPORT, "loaderResourceAsStream"),
            new Redirect("java/lang/ClassLoader", "getResource",
                    "(Ljava/lang/String;)Ljava/net/URL;", false, RESOURCE_SUPPORT, "loaderResource"),
            new Redirect("java/lang/ClassLoader", "getResources",
                    "(Ljava/lang/String;)Ljava/util/Enumeration;", false, RESOURCE_SUPPORT, "loaderResources"),
            new Redirect("java/lang/ClassLoader", "getSystemResourceAsStream",
                    "(Ljava/lang/String;)Ljava/io/InputStream;", true, RESOURCE_SUPPORT, "systemResourceAsStream"),
            new Redirect("java/lang/ClassLoader", "getSystemResource",
                    "(Ljava/lang/String;)Ljava/net/URL;", true, RESOURCE_SUPPORT, "systemResource"),
            new Redirect("java/lang/ClassLoader", "getSystemResources",
                    "(Ljava/lang/String;)Ljava/util/Enumeration;", true, RESOURCE_SUPPORT, "systemResources"),
            new Redirect("java/lang/Class", "getClassLoader",
                    "()Ljava/lang/ClassLoader;", false, LOADER_SUPPORT, "classLoader"),
            new Redirect("java/lang/Thread", "getContextClassLoader",
                    "()Ljava/lang/ClassLoader;", false, LOADER_SUPPORT, "contextClassLoader"),
            new Redirect("java/lang/ClassLoader", "getSystemClassLoader",
                    "()Ljava/lang/ClassLoader;", true, LOADER_SUPPORT, "systemClassLoader"),
            new Redirect("java/lang/System", "getenv", "()Ljava/util/Map;", true, ENV_SUPPORT, "getenv"),
            new Redirect("java/lang/module/ModuleFinder", "ofSystem", "()Ljava/lang/module/ModuleFinder;", true,
                    LOADER_SUPPORT, "systemModuleFinder"),
            new Redirect("java/lang/management/ManagementFactory", "getRuntimeMXBean",
                    "()Ljava/lang/management/RuntimeMXBean;", true, RUNTIME_PACKAGE + "ManagementSupport",
                    "runtimeMXBean"),
            new Redirect("java/lang/Runtime", "version", "()Ljava/lang/Runtime$Version;", true,
                    RUNTIME_PACKAGE + "ManagementSupport", "runtimeVersion"),
            new Redirect("java/lang/invoke/MethodHandles", "lookup", "()Ljava/lang/invoke/MethodHandles$Lookup;", true,
                    JbossLoggingSupportGenerator.SUPPORT, "nullLookup"),
            new Redirect("java/lang/invoke/MethodHandles$Lookup", "lookupClass", "()Ljava/lang/Class;", false,
                    REFLECT_SUPPORT, "lookupClass"),
            new Redirect("org/jboss/logging/Logger", "getMessageLogger",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Object;", true,
                    JbossLoggingSupportGenerator.SUPPORT, "getMessageLogger"),
            new Redirect("org/jboss/logging/Logger", "getMessageLogger",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/Class;Ljava/lang/String;Ljava/util/Locale;)"
                            + "Ljava/lang/Object;", true, JbossLoggingSupportGenerator.SUPPORT, "getMessageLogger"),
            new Redirect("org/jboss/logging/Messages", "getBundle",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/Class;)Ljava/lang/Object;", true,
                    JbossLoggingSupportGenerator.SUPPORT, "getBundle"),
            new Redirect("org/jboss/logging/Messages", "getBundle",
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/Class;Ljava/util/Locale;)Ljava/lang/Object;", true,
                    JbossLoggingSupportGenerator.SUPPORT, "getBundle"),
            new Redirect("java/lang/reflect/Executable", "getAnnotatedReturnType", "()Ljava/lang/reflect/AnnotatedType;", false,
                    REFLECT_SUPPORT, "annotatedReturnType", "(Ljava/lang/reflect/Executable;)Ljava/lang/reflect/AnnotatedType;"),
            new Redirect("java/lang/reflect/Executable", "getAnnotatedParameterTypes", "()[Ljava/lang/reflect/AnnotatedType;", false,
                    REFLECT_SUPPORT, "annotatedParameterTypes", "(Ljava/lang/reflect/Executable;)[Ljava/lang/reflect/AnnotatedType;"),
            new Redirect("java/lang/reflect/Method", "getAnnotatedReturnType", "()Ljava/lang/reflect/AnnotatedType;", false,
                    REFLECT_SUPPORT, "annotatedReturnType", "(Ljava/lang/reflect/Executable;)Ljava/lang/reflect/AnnotatedType;"),
            new Redirect("java/lang/reflect/Method", "getAnnotatedParameterTypes", "()[Ljava/lang/reflect/AnnotatedType;", false,
                    REFLECT_SUPPORT, "annotatedParameterTypes", "(Ljava/lang/reflect/Executable;)[Ljava/lang/reflect/AnnotatedType;"),
            new Redirect("java/lang/reflect/Constructor", "getAnnotatedReturnType", "()Ljava/lang/reflect/AnnotatedType;", false,
                    REFLECT_SUPPORT, "annotatedReturnType", "(Ljava/lang/reflect/Executable;)Ljava/lang/reflect/AnnotatedType;"),
            new Redirect("java/lang/reflect/Constructor", "getAnnotatedParameterTypes", "()[Ljava/lang/reflect/AnnotatedType;", false,
                    REFLECT_SUPPORT, "annotatedParameterTypes", "(Ljava/lang/reflect/Executable;)[Ljava/lang/reflect/AnnotatedType;"),
            new Redirect("java/lang/reflect/Field", "getAnnotatedType", "()Ljava/lang/reflect/AnnotatedType;", false,
                    REFLECT_SUPPORT, "annotatedFieldType"),
            new Redirect("java/lang/Module", "isExported", "(Ljava/lang/String;Ljava/lang/Module;)Z", false,
                    REFLECT_SUPPORT, "moduleIsExported"),
            new Redirect("java/lang/Module", "isExported", "(Ljava/lang/String;)Z", false,
                    REFLECT_SUPPORT, "moduleIsExported"),
            new Redirect("java/lang/Module", "isOpen", "(Ljava/lang/String;Ljava/lang/Module;)Z", false,
                    REFLECT_SUPPORT, "moduleIsOpen"),
            new Redirect("java/lang/Module", "isOpen", "(Ljava/lang/String;)Z", false,
                    REFLECT_SUPPORT, "moduleIsOpen"),
            new Redirect("java/lang/Module", "isNamed", "()Z", false,
                    REFLECT_SUPPORT, "moduleIsNamed"),
            new Redirect("java/lang/Module", "getName", "()Ljava/lang/String;", false,
                    REFLECT_SUPPORT, "moduleName"),
            new Redirect("sun/nio/ch/Net", "accept",
                    "(Ljava/io/FileDescriptor;Ljava/io/FileDescriptor;[Ljava/net/InetSocketAddress;)I", true,
                    NET_SUPPORT, "accept"),
            new Redirect("sun/nio/ch/Net", "localInetAddress", "(Ljava/io/FileDescriptor;)Ljava/net/InetAddress;", true,
                    NET_SUPPORT, "localInetAddress"),
            new Redirect("sun/nio/ch/Net", "remoteInetAddress", "(Ljava/io/FileDescriptor;)Ljava/net/InetAddress;", true,
                    NET_SUPPORT, "remoteInetAddress"),
            new Redirect("java/net/Inet4AddressImpl", "lookupAllHostAddr", "(Ljava/lang/String;)[Ljava/net/InetAddress;",
                    false, NET_SUPPORT, "lookupAllHostAddr",
                    "(Ljava/lang/Object;Ljava/lang/String;)[Ljava/net/InetAddress;"),
            new Redirect("java/util/zip/Inflater", "end", "(J)V", true, RUNTIME_PACKAGE + "InflaterSupport", "end"),
            new Redirect("java/lang/invoke/MethodHandles$Lookup", "unreflect", "(Ljava/lang/reflect/Method;)Ljava/lang/invoke/MethodHandle;", false,
                    METHOD_HANDLE_SUPPORT, "unreflect", "(Ljava/lang/Object;Ljava/lang/reflect/Method;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandles$Lookup", "unreflectGetter", "(Ljava/lang/reflect/Field;)Ljava/lang/invoke/MethodHandle;", false,
                    METHOD_HANDLE_SUPPORT, "unreflectGetter", "(Ljava/lang/Object;Ljava/lang/reflect/Field;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandles$Lookup", "unreflectSetter", "(Ljava/lang/reflect/Field;)Ljava/lang/invoke/MethodHandle;", false,
                    METHOD_HANDLE_SUPPORT, "unreflectSetter", "(Ljava/lang/Object;Ljava/lang/reflect/Field;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandles$Lookup", "unreflectConstructor", "(Ljava/lang/reflect/Constructor;)Ljava/lang/invoke/MethodHandle;", false,
                    METHOD_HANDLE_SUPPORT, "unreflectConstructor", "(Ljava/lang/Object;Ljava/lang/reflect/Constructor;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandle", "asType", "(Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;", false,
                    METHOD_HANDLE_SUPPORT, "asType", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandle", "asFixedArity", "()Ljava/lang/invoke/MethodHandle;", false,
                    METHOD_HANDLE_SUPPORT, "asFixedArity", "(Ljava/lang/Object;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandle", "bindTo", "(Ljava/lang/Object;)Ljava/lang/invoke/MethodHandle;", false,
                    METHOD_HANDLE_SUPPORT, "bindTo", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandle", "invokeWithArguments", "([Ljava/lang/Object;)Ljava/lang/Object;", false,
                    METHOD_HANDLE_SUPPORT, "invokeWithArguments", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"),
            new Redirect("java/lang/invoke/MethodHandle", "toString", "()Ljava/lang/String;", false,
                    METHOD_HANDLE_SUPPORT, "describe", "(Ljava/lang/Object;)Ljava/lang/String;"),
            new Redirect("java/lang/Class", "getProtectionDomain", "()Ljava/security/ProtectionDomain;", false,
                    LOADER_SUPPORT, "protectionDomain"),
            new Redirect("java/lang/reflect/Method", "getDefaultValue", "()Ljava/lang/Object;", false,
                    RUNTIME_PACKAGE + "AnnotationSupport", "defaultValue"),
            new Redirect("java/lang/reflect/Type", "getTypeName", "()Ljava/lang/String;", false,
                    REFLECT_SUPPORT, "typeName"),
            new Redirect("java/lang/Class", "getPackage", "()Ljava/lang/Package;", false,
                    ParameterSupportGenerator.PARAMETER_SUPPORT, "packageOf"),
            new Redirect("java/lang/reflect/Executable", "getParameters", "()[Ljava/lang/reflect/Parameter;", false,
                    ParameterSupportGenerator.PARAMETER_SUPPORT, "ofExecutable"),
            new Redirect("java/lang/reflect/Constructor", "getParameters", "()[Ljava/lang/reflect/Parameter;", false,
                    ParameterSupportGenerator.PARAMETER_SUPPORT, "ofConstructor"),
            new Redirect("java/lang/reflect/Method", "getParameters", "()[Ljava/lang/reflect/Parameter;", false,
                    ParameterSupportGenerator.PARAMETER_SUPPORT, "ofMethod"),
            new Redirect("java/lang/StackWalker", "walk", "(Ljava/util/function/Function;)Ljava/lang/Object;", false,
                    STACK_WALK_SUPPORT, "walk"),
            new Redirect("java/lang/StackWalker", "forEach", "(Ljava/util/function/Consumer;)V", false,
                    STACK_WALK_SUPPORT, "forEach"),
            new Redirect("java/lang/StackWalker", "getCallerClass", "()Ljava/lang/Class;", false,
                    STACK_WALK_SUPPORT, "getCallerClass"),
            new Redirect("java/lang/Module", "getResourceAsStream",
                    "(Ljava/lang/String;)Ljava/io/InputStream;", false, RESOURCE_SUPPORT, "moduleResourceAsStream"),
            new Redirect("java/lang/reflect/Proxy", "newProxyInstance",
                    "(Ljava/lang/ClassLoader;[Ljava/lang/Class;Ljava/lang/reflect/InvocationHandler;)Ljava/lang/Object;",
                    true, PROXY_SUPPORT, "newProxyInstance"),
            new Redirect("java/lang/reflect/Proxy", "getInvocationHandler",
                    "(Ljava/lang/Object;)Ljava/lang/reflect/InvocationHandler;", true, PROXY_SUPPORT,
                    "getInvocationHandler"),
            new Redirect("java/lang/reflect/Proxy", "isProxyClass",
                    "(Ljava/lang/Class;)Z", true, PROXY_SUPPORT, "isProxyClass"),
            new Redirect("java/lang/reflect/Method", "invoke",
                    "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false, PROXY_SUPPORT, "invoke"),
            new Redirect("java/lang/Class", "getMethods",
                    "()[Ljava/lang/reflect/Method;", false, REFLECT_SUPPORT, "getMethods"),
            new Redirect("java/lang/Class", "getDeclaredMethods",
                    "()[Ljava/lang/reflect/Method;", false, REFLECT_SUPPORT, "getDeclaredMethods"),
            new Redirect("java/lang/Class", "getMethod",
                    "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false, REFLECT_SUPPORT,
                    "getMethod"),
            new Redirect("java/lang/Class", "getDeclaredMethod",
                    "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;", false, REFLECT_SUPPORT,
                    "getDeclaredMethod"),
            new Redirect("java/lang/Class", "getConstructors",
                    "()[Ljava/lang/reflect/Constructor;", false, REFLECT_SUPPORT, "getConstructors"),
            new Redirect("java/lang/Class", "getDeclaredConstructors",
                    "()[Ljava/lang/reflect/Constructor;", false, REFLECT_SUPPORT, "getDeclaredConstructors"),
            new Redirect("java/lang/Class", "getConstructor",
                    "([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;", false, REFLECT_SUPPORT, "getConstructor"),
            new Redirect("java/lang/Class", "getDeclaredConstructor",
                    "([Ljava/lang/Class;)Ljava/lang/reflect/Constructor;", false, REFLECT_SUPPORT,
                    "getDeclaredConstructor"),
            new Redirect("java/lang/reflect/Constructor", "newInstance",
                    "([Ljava/lang/Object;)Ljava/lang/Object;", false, REFLECT_SUPPORT, "newInstance"),
            new Redirect("java/lang/Runtime", "addShutdownHook",
                    "(Ljava/lang/Thread;)V", false, SHUTDOWN_SUPPORT, "addShutdownHook"),
            new Redirect("java/lang/Runtime", "removeShutdownHook",
                    "(Ljava/lang/Thread;)Z", false, SHUTDOWN_SUPPORT, "removeShutdownHook"),
            new Redirect("java/lang/Object", "wait", "()V", false, THREAD_SUPPORT, "waitOn"),
            new Redirect("java/lang/Object", "wait", "(J)V", false, THREAD_SUPPORT, "waitOn"),
            new Redirect("java/lang/Object", "wait", "(JI)V", false, THREAD_SUPPORT, "waitOn"),
            new Redirect("java/lang/Thread", "join", "()V", false, THREAD_SUPPORT, "join"),
            new Redirect("java/lang/Thread", "join", "(J)V", false, THREAD_SUPPORT, "join"),
            new Redirect("java/lang/Thread", "join", "(Ljava/time/Duration;)Z", false, THREAD_SUPPORT, "join"),
            new Redirect("java/lang/Thread", "getThreadGroup", "()Ljava/lang/ThreadGroup;", false, THREAD_SUPPORT,
                    "getThreadGroup"),
            new Redirect("java/lang/Thread", "getState", "()Ljava/lang/Thread$State;", false, THREAD_SUPPORT, "getState"),
            new Redirect("java/lang/Thread", "virtualThreadGroup", "()Ljava/lang/ThreadGroup;", true, THREAD_SUPPORT,
                    "virtualThreadGroup"),
            new Redirect("java/lang/Thread", "isAlive", "()Z", false, THREAD_SUPPORT, "isAlive"),
            new Redirect("java/lang/Thread", "interrupt", "()V", false, THREAD_SUPPORT, "interrupt"),
            new Redirect("java/lang/Thread", "isInterrupted", "()Z", false, THREAD_SUPPORT, "isInterrupted"),
            new Redirect("java/lang/Thread", "interrupted", "()Z", true, THREAD_SUPPORT, "interrupted"),
            new Redirect("sun/nio/ch/NativeThread", "current", "()J", true, THREAD_SUPPORT, "nativeThreadCurrent"),
            // JDK 21 on Windows asks for the id of the native thread by this name
            new Redirect("sun/nio/ch/NativeThread", "currentNativeThread", "()J", true, THREAD_SUPPORT,
                    "nativeThreadCurrent"),
            new Redirect("sun/nio/ch/NativeThread", "isNativeThread", "(J)Z", true, THREAD_SUPPORT, "isNativeThread"),
            new Redirect("sun/nio/ch/NativeThread", "signal", "(J)V", true, THREAD_SUPPORT, "nativeThreadSignal"),
            new Redirect("java/lang/Thread", "runWith", "(Ljava/lang/Object;Ljava/lang/Runnable;)V", false,
                    THREAD_SUPPORT, "runWith"),
            new Redirect("java/lang/Thread", "dispatchUncaughtException", "(Ljava/lang/Throwable;)V", false,
                    THREAD_SUPPORT, "dispatchUncaught"),
            new Redirect("java/lang/VirtualThread", "dispatchUncaughtException", "(Ljava/lang/Throwable;)V", false,
                    THREAD_SUPPORT, "dispatchUncaught", "(Ljava/lang/Thread;Ljava/lang/Throwable;)V"),
            new Redirect("java/lang/Thread", "threadState", "()Ljava/lang/Thread$State;", false, THREAD_SUPPORT,
                    "getState"),
            // VirtualThread calls the method it inherits, with its own class as the owner.
            new Redirect("java/lang/VirtualThread", "runWith", "(Ljava/lang/Object;Ljava/lang/Runnable;)V", false,
                    THREAD_SUPPORT, "runWith", "(Ljava/lang/Thread;Ljava/lang/Object;Ljava/lang/Runnable;)V"),
            // The trace of an unmounted virtual thread needs StackWalker on the continuation: there is none.
            new Redirect("java/lang/VirtualThread", "tryGetStackTrace", "()[Ljava/lang/StackTraceElement;", false,
                    THREAD_SUPPORT, "unmountedStackTrace", "(Ljava/lang/Thread;)[Ljava/lang/StackTraceElement;"),
            // VirtualThread.start(container): a container with scoped values (StructuredTaskScope) passes them on.
            new Redirect("java/lang/Thread", "inheritScopedValueBindings", "(Ljdk/internal/vm/ThreadContainer;)V",
                    false, THREAD_SUPPORT, "inheritScoped",
                    "(Ljava/lang/Thread;Ljava/lang/Object;)V"),
            new Redirect("java/lang/VirtualThread", "inheritScopedValueBindings",
                    "(Ljdk/internal/vm/ThreadContainer;)V", false, THREAD_SUPPORT, "inheritScoped",
                    "(Ljava/lang/Thread;Ljava/lang/Object;)V"),
            new Redirect("java/lang/Thread", "sleep", "(J)V", true, THREAD_SUPPORT, "sleep"),
            new Redirect("java/lang/Thread", "yield", "()V", true, THREAD_SUPPORT, "yieldThread"),
            new Redirect("java/lang/Thread", "getStackTrace", "()[Ljava/lang/StackTraceElement;", false, THREAD_SUPPORT,
                    "getStackTrace"),
            new Redirect("java/lang/Thread", "getAllStackTraces", "()Ljava/util/Map;", true, THREAD_SUPPORT,
                    "getAllStackTraces"),
            new Redirect("java/lang/Thread", "getUncaughtExceptionHandler",
                    "()Ljava/lang/Thread$UncaughtExceptionHandler;", false, THREAD_SUPPORT, "getUncaughtExceptionHandler"),
            new Redirect("java/lang/Thread", "start", "(Ljdk/internal/vm/ThreadContainer;)V", false, THREAD_SUPPORT,
                    "startInContainer", "(Ljava/lang/Thread;Ljava/lang/Object;)V"),
            new Redirect("java/lang/Thread", "ofVirtual", "()Ljava/lang/Thread$Builder$OfVirtual;", true,
                    ThreadBridge.CLASS, "ofVirtual"),
            new Redirect("java/lang/Thread", "ofPlatform", "()Ljava/lang/Thread$Builder$OfPlatform;", true,
                    ThreadBridge.CLASS, "ofPlatform"),
            new Redirect("java/lang/Thread", "startVirtualThread", "(Ljava/lang/Runnable;)Ljava/lang/Thread;", true,
                    ThreadBridge.CLASS, "startVirtualThread"),
            new Redirect("java/lang/System", "getLogger",
                    "(Ljava/lang/String;)Ljava/lang/System$Logger;", true, LOGGER_SUPPORT, "getLogger"));

    private RuntimeCalls() {
    }

    /** Rewrites the calls in lowered bytecode: the stack shape (receiver + arguments) stays. */
    static void rewrite(final ClassNode classNode) {
        if (classNode.name.startsWith(RUNTIME_PACKAGE)) {
            return;
        }
        for (final MethodNode method : classNode.methods) {
            if (method.instructions == null) {
                continue;
            }
            for (final AbstractInsnNode insn : method.instructions.toArray()) {
                if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                        && "interruptLock".equals(field.name)
                        && ("java/lang/VirtualThread".equals(field.owner) || "java/lang/Thread".equals(field.owner))) {
                    // Thread's own field: Thread is provided by the C runtime, which has no such field.
                    method.instructions.set(field, new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_SUPPORT,
                            "interruptLock", "(Ljava/lang/Thread;)Ljava/lang/Object;", false));
                    continue;
                }
                if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                        && "nioBlocker".equals(field.name)
                        && ("java/lang/VirtualThread".equals(field.owner) || "java/lang/Thread".equals(field.owner))) {
                    // Before JDK 25 VirtualThread.interrupt reads the field; JDK 25 asks Thread.nioBlocker().
                    method.instructions.set(field, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "java/lang/Thread",
                            "nioBlocker", "()" + field.desc, false));
                    continue;
                }
                if (insn instanceof FieldInsnNode field && "java/lang/Thread".equals(field.owner)
                        && ("threadLocals".equals(field.name) || "inheritableThreadLocals".equals(field.name))) {
                    // Before JDK 25 ThreadLocal reads and writes these fields; the runtime has the accessor methods
                    // that JDK 25 uses instead.
                    method.instructions.set(field, accessor(field));
                    continue;
                }
                if (insn instanceof MethodInsnNode call) {
                    if (call.getOpcode() == Opcodes.INVOKESTATIC && "java/lang/Thread".equals(call.owner)
                            && "blockedOn".equals(call.name)) {
                        // Before JDK 25 Thread.blockedOn is static and for the current thread; the runtime has the
                        // method of the thread.
                        method.instructions.insertBefore(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                                "java/lang/Thread", "currentThread", "()Ljava/lang/Thread;", false));
                        method.instructions.insertBefore(call, new org.objectweb.asm.tree.InsnNode(Opcodes.SWAP));
                        method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKEVIRTUAL, call.owner, call.name,
                                call.desc, false));
                        method.maxStack++;
                        continue;
                    }
                    if (call.getOpcode() == Opcodes.INVOKESPECIAL && "java/lang/Thread".equals(call.owner)
                            && "run".equals(call.name) && "()V".equals(call.desc)) {
                        // super.run() of a JDK thread class (InnocuousThread): Thread itself is provided by the C
                        // runtime, so run what the thread was made with.
                        method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC, THREAD_SUPPORT,
                                "runTarget", "(Ljava/lang/Thread;)V", false));
                        continue;
                    }
                    final Redirect redirect = find(call.owner, call.name, call.desc);
                    if (redirect != null && call.getOpcode() == Opcodes.INVOKESPECIAL && redirect.dispatches()) {
                        // super.interrupt() of an override: the C runtime's own method, or the redirect would call
                        // the override again
                        continue;
                    }
                    if (redirect != null && (call.getOpcode() == Opcodes.INVOKESTATIC) == redirect.isStatic()) {
                        method.instructions.set(call, new MethodInsnNode(Opcodes.INVOKESTATIC,
                                redirect.targetClass(), redirect.target(), redirect.targetDesc(), false));
                    }
                }
            }
        }
    }

    /** The method of {@code Thread} that JDK 25 has for this field: {@code threadLocals()}, {@code setThreadLocals}. */
    private static MethodInsnNode accessor(final FieldInsnNode field) {
        final boolean get = field.getOpcode() == Opcodes.GETFIELD;
        final String name = get ? field.name
                : "set" + Character.toUpperCase(field.name.charAt(0)) + field.name.substring(1);
        return new MethodInsnNode(Opcodes.INVOKEVIRTUAL, field.owner, name,
                get ? "()" + field.desc : "(" + field.desc + ")V", false);
    }

    /**
     * Rewrites the calls in the IR of source classes: a virtual call carries
     * the receiver as its first argument but not in its parameter types; the
     * static call gets it in both.
     *
     * @return whether anything changed.
     */
    static boolean rewrite(final IRModule module) {
        boolean changed = false;
        for (final var function : module.functions()) {
            for (final var block : function.blocks()) {
                final var instructions = block.instructions();
                for (int i = 0; i < instructions.size(); i++) {
                    if (instructions.get(i) instanceof IRInstruction.Call call && call.function() != null) {
                        final Redirect redirect = find(call);
                        if (redirect == null) {
                            continue;
                        }
                        final List<IRType> paramTypes = new ArrayList<>(call.paramTypes());
                        if (!redirect.isStatic()) {
                            paramTypes.add(0, new IRType.Ptr(IRType.I8, "L" + redirect.owner() + ";"));
                        }
                        block.setInstruction(i, new IRInstruction.Call(CallKind.STATIC, call.returnType(),
                                paramTypes, call.result(),
                                redirect.targetClass().replace('/', '.') + "_" + MethodSymbols.symbolName(redirect.target()),
                                call.args(), call.location()));
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private static Redirect find(final String owner, final String name, final String desc) {
        for (final Redirect redirect : REDIRECTS) {
            if (redirect.owner().equals(owner) && redirect.name().equals(name) && redirect.desc().equals(desc)) {
                return redirect;
            }
        }
        return null;
    }

    /**
     * Whether the parameters of a call in the IR are those of the descriptor: the same number, and a long where
     * the descriptor has a long and an object where it has an object, so that {@code join(long)} does not take
     * {@code join(Duration)}.
     */
    private static boolean sameParameterKinds(final List<IRType> paramTypes, final Type[] arguments) {
        if (paramTypes.size() != arguments.length) {
            return false;
        }
        for (int i = 0; i < arguments.length; i++) {
            final int sort = arguments[i].getSort();
            if (sort == Type.LONG && !(paramTypes.get(i) instanceof IRType.Int integer && integer.bits() == 64)) {
                return false;
            }
            if (sort == Type.OBJECT && !(paramTypes.get(i) instanceof IRType.Ptr)) {
                return false;
            }
            if (sort == Type.INT && paramTypes.get(i) instanceof IRType.Ptr) {
                return false;
            }
        }
        return true;
    }

    private static Redirect find(final IRInstruction.Call call) {
        for (final Redirect redirect : REDIRECTS) {
            if (call.callKind() == CallKind.SPECIAL && redirect.dispatches()) {
                continue;
            }
            final boolean isStatic = call.callKind() == CallKind.STATIC;
            if (isStatic == redirect.isStatic()
                    && call.function().equals(redirect.owner().replace('/', '.') + "_" + MethodSymbols.symbolName(redirect.name()))
                    && sameParameterKinds(call.paramTypes(), Type.getArgumentTypes(redirect.desc()))) {
                return redirect;
            }
        }
        return null;
    }
}
