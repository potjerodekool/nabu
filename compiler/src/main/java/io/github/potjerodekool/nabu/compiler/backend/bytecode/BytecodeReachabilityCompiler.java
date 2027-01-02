package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import io.github.potjerodekool.nabu.backend.ir.MethodSymbols;
import io.github.potjerodekool.nabu.backend.ClosureInfo;
import io.github.potjerodekool.nabu.backend.ir.CallKind;
import io.github.potjerodekool.nabu.backend.ir.IRAnnotation;
import io.github.potjerodekool.nabu.backend.ir.IRBuilder;
import io.github.potjerodekool.nabu.backend.ir.IRField;
import io.github.potjerodekool.nabu.backend.ir.IRFunction;
import io.github.potjerodekool.nabu.backend.ir.IRModule;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import io.github.potjerodekool.nabu.backend.ir.values.IRValue;
import io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig.ReflectEntry;
import io.github.potjerodekool.nabu.tools.FileManager;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Berekent de transitieve sluiting van bytecode-only klassen (JDK en
 * libraries op het classpath, zonder Nabu-source) die bereikbaar zijn vanaf
 * de broncode en de reflectie-configuratie, en lowert
 * elke bereikte, daadwerkelijk AANGEROEPEN methode naar IR via
 * {@link BytecodeMethodLowering}.
 *
 * <p><b>Methode-niveau reachability (i.p.v. hele-klasse):</b> een eerdere
 * versie van deze klasse lowerde ELKE methode van ELKE bereikte klasse,
 * inclusief methodes die nooit aangeroepen worden. Dat liet de sluiting
 * vanaf alleen {@code java.util.regex.Pattern}/{@code Matcher} ontsporen tot
 * ~5000 klassen (bijna heel java.base: serialisatie, crypto-providers, NIO,
 * de classfile-API, ...) - niet omdat die code nodig is, maar omdat elke
 * bereikte klasse ZIJN VOLLEDIGE methodeset meesleepte, inclusief bv.
 * {@code Pattern.readObject} (Serializable), wat weer
 * {@code java.lang.invoke.MethodHandle.invokeExact} binnenhaalt - een
 * signature-polymorphic aanroepmechanisme dat niet via Nabu's gewone
 * name-mangled aanroepconventie op te lossen is, en dat de daadwerkelijke
 * acceptatietests (die niets serialiseren) nooit nodig hebben.
 *
 * <p>Deze versie lowert daarom alleen:
 * <ul>
 *   <li>voor klassen die de broncode aanroept: de methodes waarvan de
 *       NAAM in een aanroep vanuit de Nabu-source voorkomt (alle overloads,
 *       zie {@link #queueSourceCalls});</li>
 *   <li>voor klassen uit de reflectie-configuratie: de constructors en
 *       methodes die de configuratie noemt (zie {@link #queueReflectionRoot});</li>
 *   <li>voor elke andere, transitief bereikte klasse: alleen de exacte
 *       (naam+descriptor) methodes die ECHT vanuit een reeds-gelowerde
 *       bytecode-methode aangeroepen worden (zie {@link MethodRef}), plus
 *       - voor virtuele/interface-aanroepen - de overrides daarvan in elke
 *       reeds bereikte subklasse (zie {@link #virtualSignatures}/
 *       {@link #directSubtypes}: een class-hierarchy-analyse-achtige
 *       benadering, niet een volledig sluitend points-to-algoritme, maar
 *       ruim voldoende om de eerdere complete-sluiting-aanpak te vervangen
 *       zonder vtable-correctheid te verliezen voor klassen die al bereikt
 *       zijn op het moment dat de override relevant wordt).</li>
 * </ul>
 *
 * <p>{@code <clinit>} wordt, onafhankelijk van wat er verder aangeroepen
 * wordt, altijd gelowered zodra een klasse z'n "vorm" (super/interfaces/
 * velden) krijgt - static state moet correct geïnitialiseerd worden zodra
 * een klasse gebruikt wordt, ongeacht welke methode het eerst aanroept.
 *
 * <p>Klassen die al als Nabu-source gecompileerd worden (en dus al een
 * {@code IRModule} hebben via {@code IrGeneratingVisitor}) worden hier
 * overgeslagen via {@code alreadyCompiledQualifiedNames}.
 */
public final class BytecodeReachabilityCompiler {

    private final BytecodeClassLoader classLoader;
    private final Set<String> alreadyCompiledQualifiedNames;

    /** internalName -> IRBuilder, voor elke klasse waarvan de vorm al is aangemaakt. */
    private final Map<String, IRBuilder> shapeBuilders = new HashMap<>();
    /** internalName -> classNode, voor elke klasse die al via classLoader geladen is (vorm of niet). */
    private final Map<String, ClassNode> loadedClassNodes = new HashMap<>();
    private final Set<String> shapedClasses = new HashSet<>();
    private final Set<String> notFound = new HashSet<>();

    /** "ownerInternal#methodName#methodDesc" van elke al gelowerde (of als extern/abstract vastgestelde) methode. */
    private final Set<String> loweredMethods = new HashSet<>();

    /**
     * VM-gebonden klassen die de C-runtime (runtime/jcl_lite.c) zelf
     * modelleert: hun objecten zijn geen instanties met de velden uit de
     * classfile (een {@code Class} is daar bv. een naam, een {@code Method}
     * een record uit de reflectie-registry). Bytecode van deze klassen zou
     * die objecten als gewone instanties uitlezen, en werkt bovendien niet
     * zonder VM-opstart ({@code System.initPhase1}) en natives. Ze worden
     * daarom niet uit bytecode gecompileerd.
     */
    private static final Set<String> RUNTIME_PROVIDED = Set.of(
            "java/lang/Class",
            "java/lang/ClassLoader",
            "java/lang/System",
            "java/lang/Runtime",
            "java/lang/Thread",
            "java/lang/reflect/AccessibleObject",
            "java/lang/reflect/Executable",
            "java/lang/reflect/Method",
            "java/lang/reflect/Field",
            "java/lang/reflect/Constructor",
            "java/lang/reflect/Proxy");

    /**
     * Gesynthetiseerde opstartklasse: het deel van {@code System.initPhase1}
     * dat de JDK-bytecode nodig heeft, als bytecode (de native backend
     * roept {@code Bootstrap.init()} vóór de {@code <clinit>}s aan). System
     * zelf is VM-gebonden en wordt niet gecompileerd; zijn statische velden
     * zijn gewone globals.
     */
    public static final String BOOTSTRAP_CLASS = "nabu/runtime/Bootstrap";

    /** Methoden die altijd gelowered worden, ook zonder aanroep vanuit source. */
    private static final List<MethodRef> RUNTIME_ROOTS = List.of(
            new MethodRef(BOOTSTRAP_CLASS, "init", "()V", false),
            // For an exception nobody catches (nabu_throw prints it).
            new MethodRef("java/lang/Throwable", "printStackTrace", "()V", false),
            // The body of a started thread: the C runtime calls it (nabu_set_thread_run_fn).
            new MethodRef("io/github/potjerodekool/nabu/compiler/backend/bytecode/runtime/ThreadSupport",
                    "runThread", "(Ljava/lang/Thread;)V", false),
            // A notify unparks a virtual thread that waits, a virtual thread that cannot get a monitor backs off.
            new MethodRef("io/github/potjerodekool/nabu/compiler/backend/bytecode/runtime/ThreadSupport",
                    "unparkVirtual", "(Ljava/lang/Object;)V", false),
            new MethodRef("io/github/potjerodekool/nabu/compiler/backend/bytecode/runtime/ThreadSupport",
                    "backoffVirtual", "(I)V", false),
            // The run of a Thread subclass that does not override it.
            new MethodRef("io/github/potjerodekool/nabu/compiler/backend/bytecode/runtime/ThreadSupport",
                    "defaultRun", "(Ljava/lang/Thread;)V", false));

    /**
     * Klassen die de JDK alleen reflectief instantieert
     * ({@code Class.forName(naam).getDeclaredConstructor().newInstance()}),
     * per klasse die dat doet. Zodra de trigger in de sluiting zit, komt de
     * no-arg-constructor van elk doel erbij; de runtime bouwt ze dan via
     * {@code nabu_ctor_table}. Zonder deze roots zat bv. geen enkele
     * locale-provider-adapter in de sluiting en gaf String.format("%d")
     * een NullPointerException. (Vergelijkbaar met GraalVM's ingebouwde
     * reflectie-configuratie voor de JDK.)
     */
    private static final Map<String, List<String>> REFLECTIVE_INSTANTIATIONS = Map.of(
            // The message digests of the SUN provider (Provider$Service.newInstance); SecureRandom's
            // DRBG has no no-arg constructor and is not covered.
            "java/security/Provider$Service", List.of(
                    "sun/security/provider/MD2", "sun/security/provider/MD5", "sun/security/provider/SHA",
                    "sun/security/provider/SHA2$SHA224", "sun/security/provider/SHA2$SHA256",
                    "sun/security/provider/SHA5$SHA384", "sun/security/provider/SHA5$SHA512",
                    "sun/security/provider/SHA5$SHA512_224", "sun/security/provider/SHA5$SHA512_256",
                    "sun/security/provider/SHA3$SHA224", "sun/security/provider/SHA3$SHA256",
                    "sun/security/provider/SHA3$SHA384", "sun/security/provider/SHA3$SHA512"),
            // The common algorithms of the SunJCE and SunRsaSign providers (Provider$Service.newInstance);
            // only reached when the program uses javax.crypto, so other programs do not carry them.
            "javax/crypto/JceSecurity", List.of(
                    "com/sun/crypto/provider/HmacMD5", "com/sun/crypto/provider/HmacSHA1",
                    "com/sun/crypto/provider/HmacCore$HmacSHA224", "com/sun/crypto/provider/HmacCore$HmacSHA256",
                    "com/sun/crypto/provider/HmacCore$HmacSHA384", "com/sun/crypto/provider/HmacCore$HmacSHA512",
                    "com/sun/crypto/provider/AESCipher$General", "com/sun/crypto/provider/GaloisCounterMode$AESGCM",
                    "com/sun/crypto/provider/AESParameters", "sun/security/util/GCMParameters",
                    "com/sun/crypto/provider/AESKeyGenerator", "com/sun/crypto/provider/HmacMD5KeyGenerator",
                    "com/sun/crypto/provider/HmacSHA1KeyGenerator",
                    "com/sun/crypto/provider/KeyGeneratorCore$HmacKG$SHA224",
                    "com/sun/crypto/provider/KeyGeneratorCore$HmacKG$SHA256",
                    "com/sun/crypto/provider/KeyGeneratorCore$HmacKG$SHA384",
                    "com/sun/crypto/provider/KeyGeneratorCore$HmacKG$SHA512",
                    "com/sun/crypto/provider/PBKDF2Core$HmacSHA1", "com/sun/crypto/provider/PBKDF2Core$HmacSHA224",
                    "com/sun/crypto/provider/PBKDF2Core$HmacSHA256", "com/sun/crypto/provider/PBKDF2Core$HmacSHA384",
                    "com/sun/crypto/provider/PBKDF2Core$HmacSHA512"),
            "java/security/KeyPairGenerator", List.of(
                    "sun/security/rsa/RSAKeyPairGenerator$Legacy", "sun/security/rsa/RSAKeyFactory$Legacy"),
            "java/security/Signature", List.of(
                    "sun/security/rsa/RSASignature$SHA1withRSA", "sun/security/rsa/RSASignature$SHA256withRSA",
                    "sun/security/rsa/RSASignature$SHA384withRSA", "sun/security/rsa/RSASignature$SHA512withRSA"),
            // ProxySelector.<clinit> makes the default selector with Class.forName; without it getDefault() was null.
            "java/net/ProxySelector", List.of("sun/net/spi/DefaultProxySelector"),
            // The message texts of javac: resource bundle classes that only a string names.
            "com/sun/tools/javac/util/JavacMessages", List.of(
                    "com/sun/tools/javac/resources/compiler", "com/sun/tools/javac/resources/javac",
                    "com/sun/tools/javac/resources/ct", "com/sun/tools/javac/resources/version"),
            // The rules of Collator, which javac uses to sort the options of -help.
            "sun/util/locale/provider/CollatorProviderImpl", List.of("sun/text/resources/CollationData"),
            "sun/util/locale/provider/LocaleProviderAdapter", List.of(
                    "sun/util/locale/provider/JRELocaleProviderAdapter",
                    "sun/util/locale/provider/FallbackLocaleProviderAdapter"),
            // ResourceBundle-klassen van de root-locale (java.base), via
            // Bundles.findBundleOf: Class.forName(module, naam) + newInstance.
            "sun/util/resources/Bundles", List.of(
                    "sun/util/resources/CalendarData",
                    "sun/util/resources/CurrencyNames",
                    "sun/util/resources/LocaleNames",
                    "sun/util/resources/TimeZoneNames",
                    "sun/text/resources/FormatData",
                    "sun/text/resources/BreakIteratorInfo",
                    "sun/text/resources/BreakIteratorResources"));

    /**
     * {@code static void init()}:
     * <pre>
     *   SharedSecrets.setJavaLangAccess(new System$1());   // System$2 with JDK 21
     *   System.out = new PrintStream(new FileOutputStream(FileDescriptor.out), true);
     *   System.err = new PrintStream(new FileOutputStream(FileDescriptor.err), true);
     * </pre>
     * De anonieme klasse is de eigen JavaLangAccess-implementatie van de JDK
     * (die {@code System.setJavaLangAccess} installeert); o.a. de
     * UTF-8-encoder van System.out gebruikt hem.
     */
    /**
     * Vervangt de body van JDK-methoden die aan de VM/het module-systeem
     * vastzitten door bytecode die in een gesloten wereld klopt (vergelijk
     * GraalVM's substitutions). Alleen de body; de rest van de klasse blijft
     * echte JDK-bytecode.
     *
     * <ul>
     *   <li>{@code ServiceLoader.newLookupIterator()} geeft de providers uit de
     *       {@code META-INF/services}-bestanden van het classpath
     *       ({@code ServiceSupport}): service-discovery loopt in de JDK over
     *       module-layers en de class-loader-hiërarchie, die een native
     *       programma niet heeft. Zonder zulke bestanden is de iterator leeg
     *       en valt de JDK terug op zijn ingebouwde defaults (bv. locale-data
     *       in JRELocaleProviderAdapter).</li>
     * </ul>
     */
    /**
     * JDK classes that keep the real String.format: the Formatter itself and the classes with a conversion that
     * MiniFormat does not know ({@code %f}, {@code %#x}, {@code %b}...). Found by scanning the sources of java.base for
     * the patterns of its calls; every other class of the JDK only uses {@code %s %d %x %X %c %n %%} (with width).
     */
    private static final Set<String> REAL_FORMAT_CLASSES = Set.of(
            "java/util/Formatter", "java/util/DoubleSummaryStatistics", "java/util/IntSummaryStatistics",
            "java/util/LongSummaryStatistics", "java/util/IllegalFormatCodePointException",
            "jdk/internal/classfile/impl/AbstractAttributeMapper");

    /**
     * Whether the calls of String.format in this class go to MiniFormat (see there): the classes of the JDK, whose
     * messages would otherwise bring the Formatter, the locale providers and java.time into every program.
     */
    private static boolean usesMiniFormat(final String internalName) {
        if (!(internalName.startsWith("java/") || internalName.startsWith("javax/") || internalName.startsWith("jdk/")
                || internalName.startsWith("sun/") || internalName.startsWith("com/sun/"))) {
            return false;
        }
        final int nested = internalName.indexOf('$');
        return !REAL_FORMAT_CLASSES.contains(nested < 0 ? internalName : internalName.substring(0, nested));
    }

    private static ClassNode substitute(final ClassNode classNode,
                                        final java.util.function.Function<String, ClassNode> loader) {
        if (classNode == null) {
            return null;
        }
        RuntimeCalls.rewrite(classNode);
        io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions.JavaSubstitutions.apply(classNode);
        ByteArrayViewRewriter.rewrite(classNode);
        FieldVarHandleRewriter.rewrite(classNode, loader);
        MethodHandleRewriter.rewrite(classNode);
        FieldUpdaterRewriter.rewrite(classNode, loader);
        if ("org/springframework/boot/system/JavaVersion".equals(classNode.name)) {
            // Spring Boot finds out the Java version by looking for methods of JDK classes through reflection
            // (Console.isTerminal, ...); a native program has no reflection data for the JDK. The classes it runs are
            // those of the JDK the program was compiled with, which is 25.
            for (final MethodNode m : classNode.methods) {
                if ("getJavaVersion".equals(m.name) && "()Lorg/springframework/boot/system/JavaVersion;".equals(m.desc)
                        && (m.access & Opcodes.ACC_STATIC) != 0) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC,
                                "org/springframework/boot/system/JavaVersion", "TWENTY_FIVE",
                                "Lorg/springframework/boot/system/JavaVersion;"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("java/util/logging/Logger".equals(classNode.name)) {
            // java.util.logging without a LogManager (its initialization reads configuration files and starts the
            // reference queue machinery): a logger is a plain object without a manager, that logs to no handler.
            // Logback's LevelChangePropagator mirrors every level change of Spring Boot's logging to it.
            // The constructor takes the Module of the caller in current JDKs, its Class in older ones.
            final String constructor = classNode.methods.stream()
                    .filter(m -> "<init>".equals(m.name) && m.desc.endsWith("Ljava/util/logging/LogManager;Z)V"))
                    .map(m -> m.desc)
                    .findFirst().orElse(null);
            for (final MethodNode m : classNode.methods) {
                if (constructor != null && "demandLogger".equals(m.name)
                        && "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Class;)Ljava/util/logging/Logger;"
                        .equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "java/util/logging/Logger"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
                                "java/util/logging/Logger", "<init>", constructor, false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                    m.maxStack = 8;
                } else if ("checkPermission".equals(m.name) && "()V".equals(m.desc)) {
                    replaceBody(m, insns -> insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN)));
                }
            }
        }
        if ("java/lang/reflect/Parameter".equals(classNode.name)) {
            // isNamePresent asks the Executable for its real parameter data, a package-private method that the
            // Method and Constructor objects of the C runtime do not have. The names are there when ParameterSupport
            // gave the parameter one (from the MethodParameters of the class file): isNamePresent is name != null.
            for (final MethodNode m : classNode.methods) {
                if ("isNamePresent".equals(m.name) && "()Z".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        final org.objectweb.asm.tree.LabelNode none = new org.objectweb.asm.tree.LabelNode();
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                                "java/lang/reflect/Parameter", "name", "Ljava/lang/String;"));
                        insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNULL, none));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                        insns.add(none);
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                    });
                }
            }
        }
        substituteForJavac(classNode);
        skipJUnitSerialForm(classNode);
        if ("java/util/ServiceLoader".equals(classNode.name)) {
            for (final MethodNode m : classNode.methods) {
                if ("newLookupIterator".equals(m.name) && "()Ljava/util/Iterator;".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD,
                                "java/util/ServiceLoader", "service", "Ljava/lang/Class;"));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                                RuntimeCalls.RUNTIME_PACKAGE + "ServiceSupport", "lookup",
                                "(Ljava/lang/Class;)Ljava/util/Iterator;", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("java/nio/file/FileSystems$DefaultFileSystemHolder".equals(classNode.name)) {
            // The default file system provider, without the option to name another one by a property: that path
            // loads a class through the application class loader, which brings ClassLoaders, URLClassPath and the
            // jar and jrt URL handlers into every program that touches a file.
            for (final MethodNode m : classNode.methods) {
                if ("getDefaultProvider".equals(m.name)) {
                    org.objectweb.asm.tree.MethodInsnNode instance = null;
                    for (final var insn : m.instructions.toArray()) {
                        if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                                && "sun/nio/fs/DefaultFileSystemProvider".equals(call.owner)
                                && "instance".equals(call.name)) {
                            instance = call;
                            break;
                        }
                    }
                    if (instance != null) {
                        final String owner = instance.owner;
                        final String name = instance.name;
                        final String desc = instance.desc;
                        replaceBody(m, insns -> {
                            insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, owner, name, desc,
                                    false));
                            insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                        });
                    }
                }
            }
        }
        if ("jdk/internal/util/Exceptions".equals(classNode.name)) {
            // setup() reads the security property jdk.includeInExceptions, which starts the whole security framework
            // (providers, URLs, jar verification) from the error path of every URI, file and socket. The security
            // file of the JDK has jdk.includeInExceptions=hostInfoExclSocket: the text of other than socket
            // exceptions is enhanced (the input of a URISyntaxException), that of sockets, users and jars is not.
            for (final MethodNode m : classNode.methods) {
                if ("setup".equals(m.name) && "()V".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTSTATIC,
                                "jdk/internal/util/Exceptions", "enhancedNonSocketExceptionText", "Z"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTSTATIC,
                                "jdk/internal/util/Exceptions", "initialized", "Z"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
                    });
                }
            }
        }
        if (usesMiniFormat(classNode.name)) {
            // The error messages of these classes are formatted with String.format; see MiniFormat.
            for (final MethodNode m : classNode.methods) {
                for (final var insn : m.instructions.toArray()) {
                    if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && call.getOpcode() == Opcodes.INVOKESTATIC
                            && "java/lang/String".equals(call.owner) && "format".equals(call.name)
                            && "(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;".equals(call.desc)) {
                        call.owner = RuntimeCalls.RUNTIME_PACKAGE + "MiniFormat";
                    }
                }
            }
        }
        if ("jdk/internal/util/Preconditions".equals(classNode.name)) {
            // The messages of a failed range check come from String.format, which would bring the Formatter and
            // everything it uses into every program (see PreconditionsSupport).
            for (final MethodNode m : classNode.methods) {
                if ("outOfBoundsMessage".equals(m.name) && "(Ljava/lang/String;Ljava/util/List;)Ljava/lang/String;".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                                RuntimeCalls.RUNTIME_PACKAGE + "PreconditionsSupport", "outOfBoundsMessage",
                                "(Ljava/lang/String;Ljava/util/List;)Ljava/lang/String;", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("java/lang/ConditionalSpecialCasing".equals(classNode.name)) {
            // The final sigma asks a word BreakIterator for the word boundaries, which brings the locale providers,
            // resource bundles, regex and streams into every program that lower-cases a string (see FinalSigmaSupport).
            for (final MethodNode m : classNode.methods) {
                if ("isFinalCased".equals(m.name) && "(Ljava/lang/String;ILjava/util/Locale;)Z".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 1));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                                RuntimeCalls.RUNTIME_PACKAGE + "FinalSigmaSupport", "isFinalCased",
                                "(Ljava/lang/String;I)Z", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                    });
                }
            }
        }
        if ("java/util/Locale".equals(classNode.name)) {
            // The default locale of a program only has extensions when the system property user.extensions is set,
            // and parsing that brings in the locale builder and regex. Natively the property is ignored.
            for (final MethodNode m : classNode.methods) {
                if ("getDefaultExtensions".equals(m.name) && "(Ljava/lang/String;)Ljava/util/Optional;".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                                "java/util/Optional", "empty", "()Ljava/util/Optional;", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("java/lang/Package".equals(classNode.name)) {
            // The annotations of a package are those of its package-info class, found by name through a class loader
            // the Package objects of a native executable do not have: no package has annotations (Spring Data asks
            // for @NonNullApi).
            for (final MethodNode m : classNode.methods) {
                if ("getPackageInfo".equals(m.name) && "()Ljava/lang/Class;".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.LdcInsnNode(
                                org.objectweb.asm.Type.getObjectType("java/lang/Package$PackageInfoProxy")));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("sun/net/ext/ExtendedSocketOptions".equals(classNode.name)) {
            // The platform options of the jdk.net module register themselves when that class is loaded by name, which
            // a native program cannot do: there are none, the instance that says so is used.
            for (final MethodNode m : classNode.methods) {
                if ("getInstance".equals(m.name) && "()Lsun/net/ext/ExtendedSocketOptions;".equals(m.desc)) {
                    final String none = "sun/net/ext/ExtendedSocketOptions$NoExtendedSocketOptions";
                    replaceBody(m, insns -> {
                        final var present = new org.objectweb.asm.tree.LabelNode();
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, classNode.name, "instance",
                                "Lsun/net/ext/ExtendedSocketOptions;"));
                        insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNONNULL, present));
                        insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, none));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, none, "<init>", "()V",
                                false));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTSTATIC, classNode.name, "instance",
                                "Lsun/net/ext/ExtendedSocketOptions;"));
                        insns.add(present);
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, classNode.name, "instance",
                                "Lsun/net/ext/ExtendedSocketOptions;"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("java/lang/ClassValue".equals(classNode.name)) {
            // The values live in a field of java.lang.Class, which the Class objects of a native executable do not
            // have (the JDK code read garbage): they are kept by ClassValueSupport.
            final String support = RuntimeCalls.RUNTIME_PACKAGE + "ClassValueSupport";
            for (final MethodNode m : classNode.methods) {
                if ("get".equals(m.name) && "(Ljava/lang/Class;)Ljava/lang/Object;".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        final var present = new org.objectweb.asm.tree.LabelNode();
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, support, "lookup",
                                "(Ljava/lang/ClassValue;Ljava/lang/Class;)Ljava/lang/Object;", false));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, 2));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC, support, "ABSENT",
                                "Ljava/lang/Object;"));
                        insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IF_ACMPNE, present));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                                "java/lang/ClassValue", "computeValue",
                                "(Ljava/lang/Class;)Ljava/lang/Object;", false));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, 2));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, support, "store",
                                "(Ljava/lang/ClassValue;Ljava/lang/Class;Ljava/lang/Object;)Ljava/lang/Object;",
                                false));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ASTORE, 2));
                        insns.add(present);
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                    m.maxLocals = Math.max(m.maxLocals, 3);
                    m.maxStack = Math.max(m.maxStack, 4);
                } else if ("remove".equals(m.name) && "(Ljava/lang/Class;)V".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, support, "remove",
                                "(Ljava/lang/ClassValue;Ljava/lang/Class;)V", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
                    });
                }
            }
        }
        if ("jdk/internal/util/ReferencedKeyMap".equals(classNode.name)) {
            // toString is for debugging and streams over the keys; the map is the cache of every Locale.
            for (final MethodNode m : classNode.methods) {
                if ("toString".equals(m.name) && "()Ljava/lang/String;".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.LdcInsnNode("ReferencedKeyMap"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("java/io/FileOutputStream".equals(classNode.name)) {
            // The Flight Recorder variant of a write (a FileWriteEvent around it) is only for a recorder that is
            // not there: write straight away.
            for (final MethodNode m : classNode.methods) {
                if ("traceWriteBytes".equals(m.name) && "([BIIZ)V".equals(m.desc)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 2));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 3));
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 4));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
                                "java/io/FileOutputStream", "writeBytes", "([BIIZ)V", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
                    });
                }
            }
        }
        if ("java/util/Tripwire".equals(classNode.name)) {
            // A diagnostic, off unless -Djava.util.stream.tripwire=true: it logs a warning through the platform
            // logger, which brings the logger finder, the console logger and java.time into every program that
            // uses a stream or a spliterator.
            for (final MethodNode m : classNode.methods) {
                if ("trip".equals(m.name) && "(Ljava/lang/Class;Ljava/lang/String;)V".equals(m.desc)) {
                    replaceBody(m, insns -> insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN)));
                }
            }
        }
        if ("java/util/concurrent/atomic/AtomicMarkableReference".equals(classNode.name)) {
            substituteVarHandleCas(classNode, "casPair", "pair",
                    "Ljava/util/concurrent/atomic/AtomicMarkableReference$Pair;");
        }
        if ("java/lang/ScopedValue$Cache".equals(classNode.name)) {
            // The slot of a cache entry comes from the secondary seed of ThreadLocalRandom, reached through
            // SharedSecrets, which ThreadLocalRandom's class initializer fills in. That class is not
            // otherwise part of the program: take the seed from the runtime.
            for (final MethodNode m : classNode.methods) {
                for (final var insn : m.instructions.toArray()) {
                    if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call) {
                        if ("jdk/internal/access/SharedSecrets".equals(call.owner)
                                && "getJavaUtilConcurrentTLRAccess".equals(call.name)) {
                            m.instructions.set(insn, new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
                        } else if ("nextSecondaryThreadLocalRandomSeed".equals(call.name)) {
                            m.instructions.insertBefore(insn, new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
                            m.instructions.set(insn, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                                    RuntimeCalls.RUNTIME_PACKAGE + "ThreadSupport", "secondarySeed", "()I", false));
                        }
                    }
                }
            }
        }
        if ("java/util/concurrent/atomic/Striped64".equals(classNode.name)) {
            // The probe of a thread lives in Thread and is reached through ThreadLocalRandom's SharedSecrets
            // access; keep it in the runtime instead, so ThreadLocalRandom is not needed.
            for (final MethodNode m : classNode.methods) {
                if ("getProbe".equals(m.name) && "()I".equals(m.desc)) {
                    m.instructions.clear();
                    m.tryCatchBlocks.clear();
                    m.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                            RuntimeCalls.RUNTIME_PACKAGE + "ThreadSupport", "probe", "()I", false));
                    m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                } else if ("advanceProbe".equals(m.name) && "(I)I".equals(m.desc)) {
                    m.instructions.clear();
                    m.tryCatchBlocks.clear();
                    m.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, 0));
                    m.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                            RuntimeCalls.RUNTIME_PACKAGE + "ThreadSupport", "advanceProbe", "(I)I", false));
                    m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                } else {
                    for (final var insn : m.instructions.toArray()) {
                        if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                                && "jdk/internal/access/SharedSecrets".equals(call.owner)
                                && "getJavaUtilConcurrentTLRAccess".equals(call.name)) {
                            m.instructions.set(insn, new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
                        }
                    }
                }
            }
        }
        if ("java/lang/ref/Reference".equals(classNode.name)) {
            // Weak and soft references hide their referent and have the collector clear it (ReferenceSupport):
            // the constructor registers the reference when it is made, get() reads the referent through the runtime.
            final String support = RuntimeCalls.RUNTIME_PACKAGE + "ReferenceSupport";
            for (final MethodNode m : classNode.methods) {
                if ("<init>".equals(m.name) && "(Ljava/lang/Object;Ljava/lang/ref/ReferenceQueue;)V".equals(m.desc)) {
                    for (final var insn : m.instructions.toArray()) {
                        if (insn.getOpcode() == Opcodes.RETURN) {
                            final var call = new org.objectweb.asm.tree.InsnList();
                            call.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                            call.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
                            call.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, support,
                                    "register0", "(Ljava/lang/Object;Ljava/lang/Object;)V", false));
                            m.instructions.insertBefore(insn, call);
                        }
                    }
                } else if ("get".equals(m.name) && "()Ljava/lang/Object;".equals(m.desc)) {
                    m.instructions.clear();
                    m.tryCatchBlocks.clear();
                    m.instructions.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    m.instructions.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, support,
                            "get0", "(Ljava/lang/Object;)Ljava/lang/Object;", false));
                    m.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                }
            }
        }
        if ("java/lang/ref/ReferenceQueue".equals(classNode.name)) {
            // There is no reference handler thread: the references whose referent the collector cleared are put on
            // their queues when a queue is asked (after a collection).
            final String support = RuntimeCalls.RUNTIME_PACKAGE + "ReferenceSupport";
            for (final MethodNode m : classNode.methods) {
                final boolean poll = "poll".equals(m.name) && m.desc.startsWith("()");
                final boolean remove = "remove".equals(m.name) && "(J)Ljava/lang/ref/Reference;".equals(m.desc);
                if (poll || remove) {
                    m.instructions.insert(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, support,
                            "process", "()V", false));
                }
            }
        }
        if ("java/util/concurrent/ThreadLocalRandom".equals(classNode.name)) {
            // With -Djava.util.secureRandomSeed=true the seed comes from
            // SecureRandom.getSeed, which drags in the whole security-provider
            // framework (providers, PKCS7/X.509, URLs, jar verification). Not
            // set by default; the seed then comes from the clock, as here.
            for (final MethodNode m : classNode.methods) {
                for (final var insn : m.instructions.toArray()) {
                    if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && "java/security/SecureRandom".equals(call.owner)
                            && "getSeed".equals(call.name) && "(I)[B".equals(call.desc)) {
                        m.instructions.set(insn,
                                new org.objectweb.asm.tree.IntInsnNode(Opcodes.NEWARRAY, Opcodes.T_BYTE));
                    }
                }
            }
        }
        if ("javax/crypto/JceSecurity".equals(classNode.name)) {
            // The jurisdiction policy files are read from java.home and the providers are verified as
            // signed jars. A native program has neither: the policy is unrestricted and every provider
            // may be used.
            for (final MethodNode m : classNode.methods) {
                if ("<clinit>".equals(m.name)) {
                    // The placeholder URL of providers without a code base: http has no handler here.
                    for (final var insn : m.instructions.toArray()) {
                        if (insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc
                                && "http://null.oracle.com/".equals(ldc.cst)) {
                            ldc.cst = "file:///null";
                        }
                    }
                }
                if ("setupJurisdictionPolicies".equals(m.name)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "javax/crypto/CryptoPermissions"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
                                "javax/crypto/CryptoPermissions", "<init>", "()V", false));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTSTATIC,
                                "javax/crypto/JceSecurity", "defaultPolicy", "Ljavax/crypto/CryptoPermissions;"));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC,
                                "javax/crypto/JceSecurity", "defaultPolicy", "Ljavax/crypto/CryptoPermissions;"));
                        insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETSTATIC,
                                "javax/crypto/CryptoAllPermission", "INSTANCE", "Ljavax/crypto/CryptoAllPermission;"));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL,
                                "javax/crypto/CryptoPermissions", "add", "(Ljava/security/Permission;)V", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
                    });
                } else if ("canUseProvider".equals(m.name)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                    });
                } else if ("getVerificationResult".equals(m.name)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        final Set<String> noOp = NO_OP.get(classNode.name);
        if (noOp != null) {
            for (final MethodNode m : classNode.methods) {
                if (noOp.contains(m.name) && m.desc.endsWith(")V")
                        && (m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0) {
                    replaceBody(m, insns -> insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN)));
                }
            }
        }
        final Set<String> unsupported = UNSUPPORTED.get(classNode.name);
        if (unsupported != null) {
            for (final MethodNode m : classNode.methods) {
                final boolean hasBody = (m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0;
                final boolean all = unsupported.contains("*") && !m.name.startsWith("<");
                if (hasBody && (all || unsupported.contains(m.name))) {
                    replaceBody(m, insns -> throwUnsupported(insns, classNode.name + "." + m.name));
                }
            }
        }
        return classNode;
    }

    /**
     * Methods that cannot work in a native program, per class ({@code *}: all
     * methods except constructors and initializers). Method handles and
     * var handles are invoked signature-polymorphically and compiled to
     * bytecode at run time; there is no class loader to load that bytecode.
     * Their body throws {@link UnsupportedOperationException}, which keeps the
     * code they would reach (the method-handle compiler, the class-file API)
     * out of the closure. Like on the JVM, the exception only surfaces where
     * the program actually uses them; classes compiled from bytecode
     * initialize lazily.
     */
    private static final Map<String, Set<String>> UNSUPPORTED = Map.ofEntries(
            Map.entry("java/lang/invoke/MethodHandles", Set.of("*")),
            Map.entry("java/lang/invoke/MethodHandles$Lookup", Set.of("*")),
            Map.entry("java/lang/invoke/VarHandles", Set.of("*")),
            Map.entry("java/lang/invoke/LambdaForm", Set.of("compileToBytecode")),
            Map.entry("java/lang/invoke/ClassSpecializer$Factory", Set.of("*")),
            Map.entry("java/lang/invoke/InvokerBytecodeGenerator", Set.of("*")),
            Map.entry("java/lang/classfile/ClassFile", Set.of("*")),
            // Serialization reads and writes the fields of arbitrary classes
            // reflectively; the reflection metadata only covers configured
            // classes, and there is no Unsafe allocation.
            Map.entry("java/io/ObjectInputStream", Set.of("*")),
            Map.entry("java/io/ObjectOutputStream", Set.of("*")),
            Map.entry("java/io/ObjectStreamClass", Set.of("*")),
            // Pattern.CANON_EQ normalizes with the ICU classes, and a named character in a pattern reads the name
            // table (uniName.dat of the JDK modules) through the zip classes. Neither works in a native program (a
            // NullPointerException and an InternalError); without them a program that uses a regex is smaller.
            Map.entry("java/util/regex/Pattern", Set.of("normalize")),
            Map.entry("java/lang/CharacterName", Set.of("getInstance")),
            // JAXB turns a java.awt.Image into XML through AWT, which a native program does not have (and the PNG it writes
            // needs compression). Any program that has JAXB reaches it, and through it most of AWT.
            Map.entry("org/glassfish/jaxb/runtime/v2/model/impl/RuntimeBuiltinLeafInfoImpl$10", Set.of("convertToBufferedImage")));

    /**
     * Void methods whose body becomes empty. {@code Tripwire.trip} only
     * reports (through the platform logger) when a debug property is set.
     * {@code FileCleanable.register/unregister}: see the entry.
     */
    private static final Map<String, Set<String>> NO_OP = Map.of(
            "java/util/stream/Tripwire", Set.of("trip"),
            // Registering a file descriptor with the Cleaner starts the
            // cleaner thread machinery; a native program closes its files
            // with close() (an unclosed descriptor is not closed by the GC).
            "java/io/FileCleanable", Set.of("register", "unregister"),
            // A Cleaner (the common one, from CleanerFactory) starts a daemon thread that runs the cleaning
            // actions of unreachable objects; there are no threads, so nothing is cleaned.
            "jdk/internal/ref/CleanerImpl", Set.of("start"),
            // Flight Recorder events of a thrown exception: there is no recorder, and the event classes with the
            // code that fills them are in every program (Throwable calls the tracer).
            "jdk/internal/event/ThrowableTracer", Set.of("traceError", "traceThrowable"),
            // Pinning a virtual thread to its carrier while it changes a thread container: there are no
            // continuations (their classes and natives would come with it).
            "jdk/internal/vm/ContinuationSupport", Set.of("pinIfSupported", "unpinIfSupported"));

    private static void throwUnsupported(final org.objectweb.asm.tree.InsnList insns, final String what) {
        insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, "java/lang/UnsupportedOperationException"));
        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
        insns.add(new org.objectweb.asm.tree.LdcInsnNode(what + " is not supported in a native executable"));
        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
                "java/lang/UnsupportedOperationException", "<init>", "(Ljava/lang/String;)V", false));
        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ATHROW));
    }

    /**
     * Een klasse die haar veld via een {@code VarHandle} compare-and-set't:
     * VarHandles (signature-polymorf, MethodHandles.lookup() met
     * caller-sensitive controle) bestaan native niet. De {@code <clinit>}
     * zoekt de VarHandle dan niet op, en {@code casMethod(cmp, val)} wordt
     * een gesynchroniseerde vergelijk-en-zet op het veld. Zonder dit gooide
     * AtomicMarkableReference.<clinit> een IllegalCallerException, waardoor
     * elke ParallelListResourceBundle (sun.text.resources.FormatData) faalde.
     */
    private static void substituteVarHandleCas(final ClassNode classNode, final String casMethod,
                                               final String field, final String fieldDesc) {
        final String casDesc = "(" + fieldDesc + fieldDesc + ")Z";
        for (final MethodNode m : classNode.methods) {
            if ("<clinit>".equals(m.name)) {
                replaceBody(m, insns -> insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN)));
            } else if (casMethod.equals(m.name) && casDesc.equals(m.desc)) {
                m.access |= Opcodes.ACC_SYNCHRONIZED;
                replaceBody(m, insns -> {
                    final var differs = new org.objectweb.asm.tree.LabelNode();
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.GETFIELD, classNode.name, field, fieldDesc));
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                    insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IF_ACMPNE, differs));
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 2));
                    insns.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTFIELD, classNode.name, field, fieldDesc));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                    insns.add(differs);
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                });
            }
        }
    }

    /**
     * Classes of the JUnit Platform ({@code UniqueId}, {@code TestIdentifier}, ...) ask {@code ObjectStreamClass} for
     * the serial form of a helper class when they are initialized, and a native executable has no serialization:
     * without this no test can run. They get an empty list of fields.
     */
    private static void skipJUnitSerialForm(final ClassNode classNode) {
        if (!classNode.name.startsWith("org/junit/")) {
            return;
        }
        final String type = "java/io/ObjectStreamClass";
        for (final MethodNode m : classNode.methods) {
            if (!"<clinit>".equals(m.name)) {
                continue;
            }
            for (final var insn : m.instructions.toArray()) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode lookup && type.equals(lookup.owner)
                        && "lookup".equals(lookup.name)
                        && lookup.getNext() instanceof org.objectweb.asm.tree.MethodInsnNode fields
                        && "getFields".equals(fields.name)) {
                    final var empty = new org.objectweb.asm.tree.InsnList();
                    empty.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
                    empty.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
                    empty.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.ANEWARRAY, "java/io/ObjectStreamField"));
                    m.instructions.insert(fields, empty);
                    m.instructions.remove(lookup);
                    m.instructions.remove(fields);
                }
            }
        }
    }

    /** What javac needs: the zip file system for jars and the JDK of JAVA_HOME with its classes. */
    private static void substituteForJavac(final ClassNode classNode) {
        if (classNode.name.startsWith("com/sun/tools/javac/file/Locations")
                || classNode.name.startsWith("com/sun/tools/javac/platform/JDKPlatformProvider")
                || "jdk/internal/jrtfs/SystemImage".equals(classNode.name)) {
            useJdkHome(classNode);
        }
        if ("com/sun/tools/javac/file/FSInfo".equals(classNode.name)) {
            // javac looks the provider up among the installed ones; a native executable only installs those that a
            // META-INF/services file of the class path names.
            for (final MethodNode m : classNode.methods) {
                if ("getJarFSProvider".equals(m.name)) {
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW,
                                "jdk/nio/zipfs/ZipFileSystemProvider"));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL,
                                "jdk/nio/zipfs/ZipFileSystemProvider", "<init>", "()V", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                }
            }
        }
        if ("sun/nio/ch/Util".equals(classNode.name)) {
            // The read-only mapped buffer (of the JDK's modules file) is made through reflection, which a native
            // executable only has for registered constructors: call it directly.
            for (final MethodNode m : classNode.methods) {
                if ("newMappedByteBufferR".equals(m.name)) {
                    final var parameters = org.objectweb.asm.Type.getArgumentTypes(m.desc);
                    replaceBody(m, insns -> {
                        final String buffer = "java/nio/DirectByteBufferR";
                        insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, buffer));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                        int slot = 0;
                        for (final var parameter : parameters) {
                            insns.add(new org.objectweb.asm.tree.VarInsnNode(parameter.getOpcode(Opcodes.ILOAD), slot));
                            slot += parameter.getSize();
                        }
                        // the constructor also takes the memory segment, none here
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ACONST_NULL));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, buffer, "<init>",
                                "(IJLjava/io/FileDescriptor;Ljava/lang/Runnable;ZLjava/lang/foreign/MemorySegment;)V",
                                false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                    m.maxStack = 10;
                }
            }
        }
        if ("com/sun/tools/javac/platform/PlatformUtils".equals(classNode.name)) {
            // --release: the provider of ct.sym is declared by the module jdk.compiler, which a native executable does
            // not have; ServiceLoader.load(PlatformProvider.class, loader) becomes a list with that one provider.
            final String platform = "com/sun/tools/javac/platform/JDKPlatformProvider";
            for (final MethodNode m : classNode.methods) {
                for (final var insn : m.instructions.toArray()) {
                    if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                            && "java/util/ServiceLoader".equals(call.owner) && "load".equals(call.name)) {
                        final var provider = new org.objectweb.asm.tree.InsnList();
                        provider.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP2));
                        provider.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, platform));
                        provider.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP));
                        provider.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, platform, "<init>",
                                "()V", false));
                        m.instructions.insertBefore(call, provider);
                        m.instructions.set(call, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                                "java/util/List", "of", "(Ljava/lang/Object;)Ljava/util/List;", true));
                        m.maxStack += 2;
                    }
                }
            }
        }
        if (classNode.name.startsWith("com/sun/tools/javac/platform/JDKPlatformProvider")) {
            openCtSymAsZip(classNode);
        }
        if ("com/sun/source/util/Trees".equals(classNode.name)) {
            useJavacTrees(classNode);
        }
        if ("jdk/internal/perf/Perf".equals(classNode.name)) {
            // There is no performance data memory to share with monitoring tools: a counter gets its own buffer.
            for (final MethodNode m : classNode.methods) {
                if ("createLong".equals(m.name) && (m.access & Opcodes.ACC_NATIVE) != 0) {
                    m.access &= ~Opcodes.ACC_NATIVE;
                    replaceBody(m, insns -> {
                        insns.add(new org.objectweb.asm.tree.IntInsnNode(Opcodes.BIPUSH, 8));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                                "java/nio/ByteBuffer", "allocateDirect", "(I)Ljava/nio/ByteBuffer;", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                    });
                    m.maxLocals = 6;
                }
            }
        }
    }

    /**
     * {@code Trees.instance}, which processors and compiler plugins call, finds {@code JavacTrees.instance} through
     * reflection; a native executable only has that for registered methods, so both are called directly.
     */
    private static void useJavacTrees(final ClassNode classNode) {
        final String trees = "com/sun/tools/javac/api/JavacTrees";
        final String task = "javax/tools/JavaCompiler$CompilationTask";
        final String environment = "javax/annotation/processing/ProcessingEnvironment";
        for (final MethodNode m : classNode.methods) {
            if ("getJavacTrees".equals(m.name)) {
                replaceBody(m, insns -> {
                    final var other = new org.objectweb.asm.tree.LabelNode();
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                    insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.INSTANCEOF, task));
                    insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFEQ, other));
                    for (final String parameter : new String[]{task, environment}) {
                        insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                        insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, parameter));
                        insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, trees, "instance",
                                "(L" + parameter + ";)L" + trees + ";", false));
                        insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                        if (parameter.equals(task)) {
                            insns.add(other);
                        }
                    }
                });
            }
        }
    }

    /**
     * ct.sym (the API of older releases, for {@code --release}) is a zip file without the extension of one:
     * {@code FileSystems.newFileSystem(path, null)} looks for its provider among the installed ones.
     */
    private static void openCtSymAsZip(final ClassNode classNode) {
        final String zip = "jdk/nio/zipfs/ZipFileSystemProvider";
        for (final MethodNode m : classNode.methods) {
            for (final var insn : m.instructions.toArray()) {
                if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && "java/nio/file/FileSystems".equals(call.owner) && "newFileSystem".equals(call.name)
                        && "(Ljava/nio/file/Path;Ljava/lang/ClassLoader;)Ljava/nio/file/FileSystem;".equals(call.desc)) {
                    // [path, loader] -> drop the loader -> [provider, path, empty map]
                    final var provider = new org.objectweb.asm.tree.InsnList();
                    provider.add(new org.objectweb.asm.tree.InsnNode(Opcodes.POP));
                    provider.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, zip));
                    provider.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP_X1));
                    provider.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, zip, "<init>",
                            "()V", false));
                    provider.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                            "java/util/Collections", "emptyMap", "()Ljava/util/Map;", false));
                    m.instructions.insertBefore(call, provider);
                    m.instructions.set(call, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, zip,
                            "newFileSystem", "(Ljava/nio/file/Path;Ljava/util/Map;)Ljava/nio/file/FileSystem;", false));
                    m.maxStack += 3;
                }
            }
        }
    }

    /**
     * {@code System.getProperty("java.home")} becomes {@code JdkHome.get()}, and {@code FileSystems.getFileSystem}
     * (javac asks it for {@code jrt:/}) asks the {@code jrt} provider of java.base, which no services file names.
     */
    private static void useJdkHome(final ClassNode classNode) {
        final String jrt = "jdk/internal/jrtfs/JrtFileSystemProvider";
        for (final MethodNode m : classNode.methods) {
            for (final var insn : m.instructions.toArray()) {
                if (!(insn instanceof org.objectweb.asm.tree.MethodInsnNode call)) {
                    continue;
                }
                if ("java/lang/System".equals(call.owner) && "getProperty".equals(call.name)
                        && call.getPrevious() instanceof org.objectweb.asm.tree.LdcInsnNode ldc
                        && "java.home".equals(ldc.cst)) {
                    m.instructions.remove(ldc);
                    m.instructions.set(call, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC,
                            RuntimeCalls.RUNTIME_PACKAGE + "JdkHome", "get", "()Ljava/lang/String;", false));
                } else if ("java/nio/file/FileSystems".equals(call.owner) && "getFileSystem".equals(call.name)) {
                    // [uri] -> NEW: [uri, p] -> DUP_X1: [p, uri, p] -> <init>: [p, uri], receiver and argument
                    final var provider = new org.objectweb.asm.tree.InsnList();
                    provider.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.NEW, jrt));
                    provider.add(new org.objectweb.asm.tree.InsnNode(Opcodes.DUP_X1));
                    provider.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESPECIAL, jrt, "<init>",
                            "()V", false));
                    m.instructions.insertBefore(call, provider);
                    m.instructions.set(call, new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, jrt,
                            "getFileSystem", "(Ljava/net/URI;)Ljava/nio/file/FileSystem;", false));
                    m.maxStack += 2;
                }
            }
        }
    }

    private static void replaceBody(final MethodNode method,
                                    final java.util.function.Consumer<org.objectweb.asm.tree.InsnList> body) {
        final var insns = new org.objectweb.asm.tree.InsnList();
        body.accept(insns);
        method.instructions = insns;
        method.tryCatchBlocks = new ArrayList<>();
        method.localVariables = null;
        method.maxStack = Math.max(method.maxStack, 3);
    }

    /**
     * The anonymous class of {@code java.lang.System} that implements {@code JavaLangAccess} in the running JDK: which
     * one that is differs (JDK 21: {@code System$2}, {@code System$1} being a {@code PrivilegedAction}; JDK 25:
     * {@code System$1}).
     */
    static Class<?> javaLangAccessClass() {
        for (int i = 1; i < 10; i++) {
            try {
                final Class<?> c = Class.forName("java.lang.System$" + i, false, Object.class.getClassLoader());
                for (final Class<?> implemented : c.getInterfaces()) {
                    if ("jdk.internal.access.JavaLangAccess".equals(implemented.getName())) {
                        return c;
                    }
                }
            } catch (ClassNotFoundException e) {
                break;
            }
        }
        throw new IllegalStateException("java.lang.System of this JDK has no JavaLangAccess implementation");
    }

    private static ClassNode bootstrapClass() {
        final ClassNode node = new ClassNode();
        node.version = org.objectweb.asm.Opcodes.V17;
        node.access = org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_FINAL
                | org.objectweb.asm.Opcodes.ACC_SUPER;
        node.name = BOOTSTRAP_CLASS;
        node.superName = "java/lang/Object";

        final MethodNode init = new MethodNode(org.objectweb.asm.Opcodes.ACC_PUBLIC
                | org.objectweb.asm.Opcodes.ACC_STATIC, "init", "()V", null, null);
        final var code = init.instructions;
        final Class<?> access = javaLangAccessClass();
        final String accessName = access.getName().replace('.', '/');
        code.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW, accessName));
        code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
        // Its constructor takes nothing, or a (null) SecurityManager in older JDKs.
        String accessCtorDesc = "()V";
        try {
            access.getDeclaredConstructor();
        } catch (NoSuchMethodException e) {
            accessCtorDesc = "(Ljava/lang/SecurityManager;)V";
            code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ACONST_NULL));
        }
        code.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,
                accessName, "<init>", accessCtorDesc, false));
        code.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESTATIC,
                "jdk/internal/access/SharedSecrets", "setJavaLangAccess",
                "(Ljdk/internal/access/JavaLangAccess;)V", false));
        for (final String stream : List.of("out", "err")) {
            code.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW, "java/io/PrintStream"));
            code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
            code.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW, "java/io/FileOutputStream"));
            code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
            code.add(new org.objectweb.asm.tree.FieldInsnNode(org.objectweb.asm.Opcodes.GETSTATIC,
                    "java/io/FileDescriptor", stream, "Ljava/io/FileDescriptor;"));
            code.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,
                    "java/io/FileOutputStream", "<init>", "(Ljava/io/FileDescriptor;)V", false));
            code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ICONST_1));
            code.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,
                    "java/io/PrintStream", "<init>", "(Ljava/io/OutputStream;Z)V", false));
            code.add(new org.objectweb.asm.tree.FieldInsnNode(org.objectweb.asm.Opcodes.PUTSTATIC,
                    "java/lang/System", stream, "Ljava/io/PrintStream;"));
        }
        // System.in = new BufferedInputStream(new FileInputStream(FileDescriptor.in)),
        // as in System.initPhase1. Without it System.in was null.
        code.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW, "java/io/BufferedInputStream"));
        code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
        code.add(new org.objectweb.asm.tree.TypeInsnNode(org.objectweb.asm.Opcodes.NEW, "java/io/FileInputStream"));
        code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.DUP));
        code.add(new org.objectweb.asm.tree.FieldInsnNode(org.objectweb.asm.Opcodes.GETSTATIC,
                "java/io/FileDescriptor", "in", "Ljava/io/FileDescriptor;"));
        code.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,
                "java/io/FileInputStream", "<init>", "(Ljava/io/FileDescriptor;)V", false));
        code.add(new org.objectweb.asm.tree.MethodInsnNode(org.objectweb.asm.Opcodes.INVOKESPECIAL,
                "java/io/BufferedInputStream", "<init>", "(Ljava/io/InputStream;)V", false));
        code.add(new org.objectweb.asm.tree.FieldInsnNode(org.objectweb.asm.Opcodes.PUTSTATIC,
                "java/lang/System", "in", "Ljava/io/InputStream;"));
        code.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.RETURN));
        init.maxStack = 6;
        init.maxLocals = 0;
        node.methods.add(init);
        return node;
    }
    /** {@code owner#name}-paren die al vanuit een Nabu-source-aanroep op de worklist gezet zijn. */
    private final Set<String> sourceQueued = new HashSet<>();

    /**
     * ownerInternal -> "methodName#methodDesc" die virtueel/interface tegen
     * die exacte klasse is aangeroepen - voor override-propagatie naar
     * (nu of later bereikte) subklassen.
     */
    private final Map<String, Set<String>> virtualSignatures = new HashMap<>();

    /** ancestorInternal (superklasse OF interface) -> reeds ontdekte directe subtypes. */
    private final Map<String, Set<String>> directSubtypes = new HashMap<>();

    /**
     * ancestorInternal -> alle reeds gevormde (transitieve) subtypes. Voor
     * richting (b) volstaat {@link #directSubtypes} niet: die keten heeft een
     * gat zolang een tussenliggende klasse nog niet gevormd is. Integer werd
     * gevormd vóór Number; toen Object.toString() daarna virtueel werd
     * geregistreerd, bereikte de propagatie Integer niet (Object -> Number
     * ontbrak nog) en wees Integers vtable-slot naar Object.toString.
     */
    private final Map<String, Set<String>> transitiveSubtypes = new HashMap<>();

    /**
     * Classes whose instances exist at run time: {@code NEW} in lowered
     * bytecode, a constructor called from source, or a constructor reachable
     * through reflection. Overrides are only lowered for these (rapid type
     * analysis); a class that only appears as a type (a field, a cast, a
     * superclass) keeps its inherited vtable entries.
     */
    private final Set<String> instantiated = new HashSet<>();


    /**
     * Classes that are initialized at run time (JLS 12.4.1): instantiated,
     * a static field accessed, a static method called, or a subclass
     * initialized. Only these get their {@code <clinit>} lowered.
     */
    private final Set<String> initialized = new HashSet<>();

    private final Deque<String> shapeWorklist = new ArrayDeque<>();
    private final Deque<MethodRef> methodWorklist = new ArrayDeque<>();
    private final Deque<String> initWorklist = new ArrayDeque<>();
    private final Deque<String> instantiateWorklist = new ArrayDeque<>();

    /**
     * {@code -Dnabu.reachability.why=<text>}: print, for every lowered method
     * whose name contains the text, the chain of reasons back to a root.
     * For finding out why the closure contains a class.
     */
    private static final String WHY = System.getProperty("nabu.reachability.why");

    /** Node -> the node that put it on a worklist (only with {@link #WHY}). */
    private final Map<String, String> why = new HashMap<>();

    /** The node being processed, recorded as the reason for what it queues. */
    private String context = "root";

    private void queueMethod(final MethodRef ref) {
        noteCaller(methodNode(ref.ownerInternalName(), ref.name(), ref.desc()));
        methodWorklist.add(ref);
    }

    private void queueInit(final String internalName) {
        why.putIfAbsent("init " + internalName, context);
        initWorklist.add(internalName);
    }

    private void queueInstantiate(final String internalName) {
        why.putIfAbsent("new " + internalName, context);
        instantiateWorklist.add(internalName);
    }

    /**
     * The first caller of a method. A method that was queued as a root (all methods of the main class are) gets the
     * caller that is found later, so the report shows how the program reaches it; not when that caller is itself
     * reached through the method.
     */
    private void noteCaller(final String node) {
        final String first = why.putIfAbsent(node, context);
        if (!"reflection config".equals(first) || context.indexOf('(') < 0) {
            return;
        }
        final List<String> chain = callers(context);
        // Every method that can be invoked reflectively is "called" by the generated invoker: that says nothing.
        if (!chain.contains(node) && chain.stream().noneMatch(n -> n.contains("/ReflectionData."))) {
            why.put(node, context);
        }
    }

    private static String methodNode(final String owner, final String name, final String desc) {
        return owner + "." + name + (desc != null ? desc : "");
    }

    /**
     * {@code -Dnabu.reachability.stats=<depth>}: print the lowered methods and the shaped classes per package prefix of
     * {@code depth} segments (for example 3: org/hibernate/query), the largest first. For finding what makes the
     * closure big.
     */
    private void printStats() {
        final String configured = System.getProperty("nabu.reachability.stats");
        if (configured == null) {
            return;
        }
        final int depth = Math.max(1, Integer.parseInt(configured.trim()));
        final Map<String, int[]> perPackage = new HashMap<>();
        for (final String key : loweredMethods) {
            perPackage.computeIfAbsent(packagePrefix(key.substring(0, key.indexOf('#')), depth), k -> new int[2])[0]++;
        }
        for (final String shaped : shapedClasses) {
            perPackage.computeIfAbsent(packagePrefix(shaped, depth), k -> new int[2])[1]++;
        }
        System.err.println("[BytecodeReachability] stats (methods / classes per package prefix):");
        perPackage.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]))
                .limit(60)
                .forEach(e -> System.err.println("[BytecodeReachability]   " + e.getValue()[0] + " / "
                        + e.getValue()[1] + "  " + e.getKey()));
    }

    private static String packagePrefix(final String internalName, final int depth) {
        int end = -1;
        for (int i = 0; i < depth; i++) {
            end = internalName.indexOf('/', end + 1);
            if (end < 0) {
                return internalName.contains("/") ? internalName.substring(0, internalName.lastIndexOf('/')) : "(default)";
            }
        }
        return internalName.substring(0, end);
    }

    private void printWhy() {
        if (WHY == null) {
            return;
        }
        if (WHY.startsWith("@")) {
            // "@prefix": the edges that enter the classes under prefix.
            final String prefix = WHY.substring(1);
            final Set<String> edges = new java.util.TreeSet<>();
            for (final var entry : why.entrySet()) {
                if (entry.getKey().replaceFirst("^(init|new) ", "").startsWith(prefix)
                        && !entry.getValue().replaceFirst("^(init|new) ", "").startsWith(prefix)) {
                    edges.add(entry.getValue() + "\n    -> " + entry.getKey());
                }
            }
            edges.forEach(edge -> System.err.println("[BytecodeReachability] enters " + edge));
            return;
        }
        for (final String node : why.keySet()) {
            if (!node.contains(WHY)) {
                continue;
            }
            final StringBuilder chain = new StringBuilder("[BytecodeReachability] why " + node);
            final Set<String> seen = new HashSet<>();
            for (String next = why.get(node); next != null && seen.add(next); next = why.get(next)) {
                chain.append("\n    <- ").append(next);
            }
            System.err.println(chain);
        }
    }

    private final List<IRModule> resultModules = new ArrayList<>();

    private int methodsLowered = 0;
    private int classesShaped = 0;

    public BytecodeReachabilityCompiler(final FileManager fileManager,
                                        final Set<String> alreadyCompiledQualifiedNames) {
        this(fileManager, alreadyCompiledQualifiedNames, null);
    }

    /** Resource path → contents of the application resources to embed (see {@link EmbeddedResources}). */
    private Map<String, List<byte[]>> applicationResources = Map.of();

    private LambdaClassNumbers lambdaNumbers = new LambdaClassNumbers();

    /** The numbering shared with the lambdas of the source modules of the same compilation. */
    public void setLambdaNumbers(final LambdaClassNumbers lambdaNumbers) {
        this.lambdaNumbers = lambdaNumbers;
    }

    public void setApplicationResources(final Map<String, List<byte[]>> applicationResources) {
        this.applicationResources = applicationResources;
    }

    /** Classes generated for this program (dynamic proxies, reflection data), by internal name. */
    private Map<String, ClassNode> generatedClasses = generateClasses(List.of(), Map.of());

    /** The proxy classes to generate (proxy configuration) and the methods reflection knows (reflection configuration). */
    public void setDynamicAccess(final List<ProxyClassGenerator.ProxySpec> proxies,
                                 final Map<String, ReflectionDataGenerator.ClassMethods> reflectionMethods) {
        this.generatedClasses = generateClasses(proxies, reflectionMethods);
    }

    private static Map<String, ClassNode> generateClasses(
            final List<ProxyClassGenerator.ProxySpec> proxies,
            final Map<String, ReflectionDataGenerator.ClassMethods> reflectionMethods) {
        final Map<String, ClassNode> classes = new java.util.LinkedHashMap<>(ProxyClassGenerator.generate(proxies));
        classes.put(ParameterSupportGenerator.PARAMETER_SUPPORT, ParameterSupportGenerator.generate());
        classes.put(JbossLoggingSupportGenerator.SUPPORT, JbossLoggingSupportGenerator.generate());
        classes.put(ReflectionDataGenerator.REFLECTION_DATA, ReflectionDataGenerator.generate(reflectionMethods,
                ProxyClassGenerator.dispatchedMethods(proxies)));
        return classes;
    }

    public BytecodeReachabilityCompiler(final FileManager fileManager,
                                        final Set<String> alreadyCompiledQualifiedNames,
                                        final String jdkHomeOverride) {
        this.classLoader = new BytecodeClassLoader(fileManager, jdkHomeOverride);
        this.alreadyCompiledQualifiedNames = alreadyCompiledQualifiedNames;
    }

    /**
     * @param reflectionRoots klassen die het programma via reflectie gebruikt,
     *                          uit de GraalVM-configuratie
     *                          ({@code META-INF/native-image/**}). De rest van
     *                          de sluiting volgt uit de aanroepen in de
     *                          broncode en in de gelowerde bytecode.
     * @param alreadyCompiledModules de Nabu-source IRModules die al gebouwd
     *                          zijn - gescand op aanroepen naar JDK- en
     *                          library-klassen.
     * @return een IRModule per bereikte, nog niet gecompileerde klasse.
     */
    public List<IRModule> compileClosure(final List<ReflectEntry> reflectionRoots,
                                         final List<IRModule> alreadyCompiledModules) {
        final long start = System.nanoTime();
        ClosureInfo.reset(this::callers);

        for (final ReflectEntry root : reflectionRoots) {
            queueReflectionRoot(root);
        }
        // Configured proxy classes are roots, whole (as with GraalVM): their
        // methods are reached through interface calls, also on source
        // interfaces, which the closure does not follow.
        for (final String generated : generatedClasses.keySet()) {
            if (!ProxyClassGenerator.PROXY_CLASSES.equals(generated)
                    && !ReflectionDataGenerator.REFLECTION_DATA.equals(generated)
                    && !JbossLoggingSupportGenerator.SUPPORT.equals(generated)) {
                queueReflectionRoot(new ReflectEntry(generated, true, true, true, true, List.of(), List.of()));
            }
        }
        for (final MethodRef root : RUNTIME_ROOTS) {
            ensureShape(root.ownerInternalName());
            queueInit(root.ownerInternalName());
            queueMethod(root);
        }
        // System.getProperties() hands out a real java.util.Properties built by the runtime (nabu_properties_meta):
        // its constructor and setProperty have to be there, also in a program that does not use Properties.
        ensureShape("java/util/Properties");
        queueInstantiate("java/util/Properties");
        queueMethod(new MethodRef("java/util/Properties", "<init>", "()V", false));
        queueMethod(new MethodRef("java/util/Properties", "setProperty",
                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", false));
        // System.getProperty, clearProperty and setProperties work on that object once it exists.
        queueMethod(new MethodRef("java/util/Properties", "getProperty",
                "(Ljava/lang/String;)Ljava/lang/String;", false));
        queueMethod(new MethodRef("java/util/Properties", "remove",
                "(Ljava/lang/Object;)Ljava/lang/Object;", false));
        // The C runtime creates these exceptions as real objects
        // (nabu_exception_table), through their (String) constructor.
        for (final String exception : io.github.potjerodekool.nabu.backend.RuntimeExceptions.CLASSES) {
            ensureShape(exception);
            queueInstantiate(exception);
            queueMethod(new MethodRef(exception, "<init>", "(Ljava/lang/String;)V", false));
        }

        drainWorklists();

        // Nabu-source roept methodes aan van JDK- en library-klassen, ook van
        // klassen die pas via de sluiting gevormd zijn
        // (bv. `new LinkedHashSet(collection)`); zonder die methodes te
        // loweren bindt zo'n call in de backend aan een toevallig wél
        // gelowerde overload met een ander parameterprofiel. Herhalen tot er
        // niets meer bijkomt: elke ronde kan nieuwe klassen vormen.
        // Resource lookups in source go to ResourceSupport, as in bytecode.
        final Set<String> sourceAnnotationTypes = new HashSet<>();
        for (final IRModule module : alreadyCompiledModules) {
            if (io.github.potjerodekool.nabu.lang.Flags.hasFlag(module.flags,
                    io.github.potjerodekool.nabu.lang.Flags.ANNOTATION)) {
                sourceAnnotationTypes.add(module.name.replace('.', '/'));
            }
        }
        for (final IRModule module : alreadyCompiledModules) {
            RuntimeCalls.rewrite(module);
            SourceAnnotationAccessors.implement(module, type -> {
                if (sourceAnnotationTypes.contains(type)) {
                    return true;
                }
                // An annotation type from a library: its class file says.
                final ClassNode node = loadClassNode(type);
                return node != null && (node.access & Opcodes.ACC_ANNOTATION) != 0;
            });
        }
        // What a source class inherits from a library superclass is not compiled from source
        // (SimpleFileVisitor.preVisitDirectory when only the interface method is called): the
        // superclass counts as instantiated.
        for (final IRModule module : alreadyCompiledModules) {
            if (module.superType() instanceof IRType.Ptr(IRType pointee, String descriptor)
                    && descriptor != null && descriptor.startsWith("L") && descriptor.endsWith(";")
                    && !"Ljava/lang/Object;".equals(descriptor)) {
                final String superName = descriptor.substring(1, descriptor.length() - 1);
                if (!alreadyCompiledQualifiedNames.contains(superName.replace('/', '.'))) {
                    context = "superclass of " + module.name;
                    ensureShape(superName);
                    queueInstantiate(superName);
                }
            }
        }
        // The interfaces of a source class: an interface that declares no method itself
        // (UnaryOperator) is never called, yet its superinterfaces (Function.apply) decide which
        // itable slots the class fills.
        for (final IRModule module : alreadyCompiledModules) {
            for (final IRType itf : module.interfaces()) {
                if (itf instanceof IRType.Ptr(IRType pointee, String descriptor)
                        && descriptor != null && descriptor.startsWith("L") && descriptor.endsWith(";")) {
                    final String itfName = descriptor.substring(1, descriptor.length() - 1);
                    if (!alreadyCompiledQualifiedNames.contains(itfName.replace('/', '.'))) {
                        context = "interface of " + module.name;
                        ensureShape(itfName);
                    }
                }
            }
        }
        final Map<String, Boolean> sourceCalls = collectSourceCalls(alreadyCompiledModules);
        while (queueSourceCalls(sourceCalls) | queueReflectiveInstantiations()) {
            drainWorklists();
        }

        // builder.build() geeft steeds hetzelfde (muterende) IRModule-object
        // terug - dus pas HIER, nadat de worklist volledig uitgeput is (alle
        // methodes van elke gevormde klasse zijn dan toegevoegd), elke
        // klasse's module precies één keer aan het resultaat toevoegen.
        for (final IRBuilder builder : shapeBuilders.values()) {
            resultModules.add(builder.build());
        }

        final long totalMs = (System.nanoTime() - start) / 1_000_000L;
        System.err.println("[BytecodeReachability] closure done: " + classesShaped
                + " classes shaped, " + methodsLowered + " methods lowered, "
                + notFound.size() + " not found/skipped, total " + totalMs + " ms, of which lowering "
                + loweringNanos / 1_000_000L + " ms");
        printWhy();
        printStats();

        return resultModules;
    }

    /**
     * Sluiting met hele klassen als wortel (alle constructors en methodes),
     * zonder broncode. Voor tests.
     */
    public List<IRModule> compileClosure(final Iterable<String> rootInternalNames) {
        final List<ReflectEntry> roots = new ArrayList<>();
        for (final String root : rootInternalNames) {
            roots.add(new ReflectEntry(root, true, true, true, true, List.of(), List.of()));
        }
        return compileClosure(roots, List.of());
    }

    /**
     * Vormt een klasse uit de reflectie-configuratie en zet de leden die de
     * configuratie noemt op de worklist: constructors en methodes volgens de
     * {@code all*}-vlaggen, plus de expliciet genoemde methodes (alle
     * overloads met die naam). Velden horen bij de vorm.
     */
    private void queueReflectionRoot(final ReflectEntry root) {
        final String internal = root.name().replace('.', '/');
        context = "reflection config";
        if (alreadyCompiledQualifiedNames.contains(internal.replace('/', '.'))) {
            return;
        }
        final ClassNode classNode = loadClassNode(internal);
        if (classNode == null) {
            System.err.println("[BytecodeReachability] warning: class " + root.name()
                    + " from the native-image configuration was not found");
            return;
        }
        ensureShape(internal);
        if (!shapedClasses.contains(internal)) {
            return;
        }
        initializeStringConstants(classNode);
        queueInit(internal);
        if (root.allDeclaredConstructors() || root.allPublicConstructors()
                || root.methods().stream().anyMatch(m -> "<init>".equals(m.name()))) {
            queueInstantiate(internal);
        }
        for (final MethodNode methodNode : classNode.methods) {
            final boolean isPublic = (methodNode.access & Opcodes.ACC_PUBLIC) != 0;
            final boolean wanted;
            if ("<init>".equals(methodNode.name)) {
                wanted = root.allDeclaredConstructors() || (root.allPublicConstructors() && isPublic);
            } else if ("<clinit>".equals(methodNode.name)) {
                wanted = false;
            } else {
                wanted = root.allDeclaredMethods() || (root.allPublicMethods() && isPublic);
            }
            if (wanted) {
                queueMethod(new MethodRef(internal, methodNode.name, methodNode.desc, false));
            }
        }
        for (final var method : root.methods()) {
            queueMethod(new MethodRef(internal, method.name(), null, false));
        }
    }

    /**
     * A static final String with a {@code ConstantValue} is not set by {@code <clinit>} (javac inlines its uses) and
     * its global stays null, a String object cannot be a static initializer here. A class that reflection can read it
     * of (SpEL's {@code T(Constants).DEFAULT_API_DOCS_URL}) gets the assignments at the start of its {@code <clinit>}.
     */
    private static void initializeStringConstants(final ClassNode classNode) {
        final org.objectweb.asm.tree.InsnList assignments = new org.objectweb.asm.tree.InsnList();
        for (final org.objectweb.asm.tree.FieldNode field : classNode.fields) {
            if ((field.access & Opcodes.ACC_STATIC) != 0 && field.value instanceof String text) {
                assignments.add(new org.objectweb.asm.tree.LdcInsnNode(text));
                assignments.add(new org.objectweb.asm.tree.FieldInsnNode(Opcodes.PUTSTATIC, classNode.name,
                        field.name, field.desc));
            }
        }
        if (assignments.size() == 0) {
            return;
        }
        MethodNode clinit = null;
        for (final MethodNode m : classNode.methods) {
            if ("<clinit>".equals(m.name)) {
                clinit = m;
                break;
            }
        }
        if (clinit == null) {
            clinit = new MethodNode(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            clinit.instructions.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
            clinit.maxLocals = 0;
            classNode.methods.add(clinit);
        }
        clinit.instructions.insert(assignments);
        clinit.maxStack = Math.max(clinit.maxStack, 1);
    }

    /** Alle aanroepdoelen uit de Nabu-source-modules, met of de aanroep virtueel dispatcht. */
    private static Map<String, Boolean> collectSourceCalls(final List<IRModule> modules) {
        final Map<String, Boolean> calls = new HashMap<>();
        for (final IRModule module : modules) {
            // A static field of a library class that source reads or writes (BreakIterator.DONE) is an external
            // global named owner_field: the owner is shaped and initialized like the owner of a call, or the global
            // is declared without the constant value the class file gives it.
            for (final var global : module.globals().values()) {
                if (global.linkage() == io.github.potjerodekool.nabu.backend.ir.IRGlobal.Linkage.EXTERNAL
                        && global.isStatic()) {
                    calls.putIfAbsent(global.name(), false);
                }
            }
            for (final var fn : module.functions()) {
                for (final var block : fn.blocks()) {
                    for (final IRInstruction insn : block.instructions()) {
                        if (insn instanceof IRInstruction.Call call && call.function() != null) {
                            final boolean virtual = call.callKind() == CallKind.VIRTUAL
                                    || call.callKind() == CallKind.INTERFACE;
                            calls.merge(call.function(), virtual, Boolean::logicalOr);
                        }
                    }
                }
            }
        }
        return calls;
    }

    /**
     * Zet voor elke source-aanroep naar een al gevormde bytecode-klasse de
     * aangeroepen methode op de worklist. De aanroepnaam draagt geen
     * descriptor, dus alle overloads met die naam worden gelowered (zelfde
     * afweging als {@link #findCalledSeedMethodNames}).
     *
     * @return of er iets nieuws op de worklist is gezet.
     */
    private boolean queueSourceCalls(final Map<String, Boolean> sourceCalls) {
        boolean queued = false;
        context = "source";
        // De source-frontend schrijft de eigenaar van een constructor-aanroep
        // met underscores (`java_util_LinkedHashSet_init`) en die van een
        // methode-aanroep met punten; daarom op de underscore-vorm matchen.
        final Map<String, String> shapedByFlatName = new HashMap<>();
        for (final String shaped : shapedClasses) {
            shapedByFlatName.put(shaped.replace('/', '_'), shaped);
        }
        for (final var entry : sourceCalls.entrySet()) {
            final String function = entry.getKey();
            for (int split = function.indexOf('_'); split > 0; split = function.indexOf('_', split + 1)) {
                String owner = shapedByFlatName.get(
                        function.substring(0, split).replace('.', '_'));
                if (owner == null) {
                    owner = shapeSourceReferencedClass(function.substring(0, split));
                }
                if (owner == null || split + 1 >= function.length()) {
                    continue;
                }
                String name = function.substring(split + 1);
                if ("init".equals(name) || "super".equals(name)) {
                    // super(...) of a source class that extends a library class calls its constructor.
                    name = "<init>";
                } else if ("clinit".equals(name)) {
                    name = "<clinit>";
                } else {
                    name = MethodSymbols.methodName(name);
                }
                if (sourceQueued.add(owner + "#" + name)) {
                    queueMethod(new MethodRef(owner, name, null, entry.getValue()));
                    // Source can also read the class's static fields, which
                    // this scan does not see; initialize it on any call.
                    queueInit(owner);
                    if ("<init>".equals(name)) {
                        queueInstantiate(owner);
                    }
                    queued = true;
                }
            }
        }
        return queued;
    }

    private final Set<String> reflectiveQueued = new HashSet<>();

    /**
     * Zet de no-arg-constructors uit {@link #REFLECTIVE_INSTANTIATIONS} op de
     * worklist voor elke trigger die inmiddels gevormd is.
     *
     * @return of er iets nieuws op de worklist is gezet.
     */
    /** Whether the compiler creates objects of this class (binary name) for the JDK through reflection. */
    public static boolean isReflectivelyInstantiated(final String name) {
        final String internal = name.replace('.', '/');
        return REFLECTIVE_INSTANTIATIONS.values().stream().anyMatch(targets -> targets.contains(internal));
    }

    private boolean queueReflectiveInstantiations() {
        boolean queued = false;
        context = "reflective instantiation";
        // sorted: Map.of iterates in an order that differs from run to run, and the order of queueing is the order of the functions in the executable
        for (final var entry : new java.util.TreeMap<>(REFLECTIVE_INSTANTIATIONS).entrySet()) {
            if (!shapedClasses.contains(entry.getKey())) {
                continue;
            }
            for (final String target : entry.getValue()) {
                if (!reflectiveQueued.add(target) || loadClassNode(target) == null) {
                    continue;
                }
                ensureShape(target);
                if (shapedClasses.contains(target)) {
                    queueMethod(new MethodRef(target, "<init>", "()V", false));
                    queueInstantiate(target);
                    queued = true;
                }
            }
        }
        return queued;
    }

    /** Eigenaar-kandidaten die {@link #shapeSourceReferencedClass} al probeerde. */
    private final Set<String> triedSourceOwners = new HashSet<>();

    /**
     * Een klasse die alleen vanuit Nabu-source aangeroepen wordt (picocli's
     * {@code new ProcessBuilder(cmd)}) zit nog niet in de sluiting;
     * vorm haar alsnog als de aanroepnaam een laadbare klasse noemt. Anders
     * bleven constructor én methodes ongedefinieerd (link-fout).
     *
     * @param prefix de eigenaar-vorm uit de aanroepnaam: met punten
     *               ({@code java.lang.ProcessBuilder}) of, bij een
     *               constructor, met underscores ({@code java_lang_ProcessBuilder}).
     * @return de interne naam als de klasse nu gevormd is, anders null.
     */
    private String shapeSourceReferencedClass(final String prefix) {
        final String internal = prefix.indexOf('.') >= 0
                ? prefix.replace('.', '/')
                : prefix.replace('_', '/');
        final int slash = internal.lastIndexOf('/');
        if (slash <= 0 || slash + 1 >= internal.length()
                || !Character.isUpperCase(internal.charAt(slash + 1))) {
            return null;
        }
        if (alreadyCompiledQualifiedNames.contains(internal)
                || alreadyCompiledQualifiedNames.contains(internal.replace('/', '.'))
                || notFound.contains(internal)
                || !triedSourceOwners.add(internal)) {
            return null;
        }
        if (loadClassNode(internal) == null) {
            return null;
        }
        ensureShape(internal);
        if (!shapedClasses.contains(internal)) {
            return null;
        }
        queueInit(internal);
        return internal;
    }

    private void drainWorklists() {
        while (!methodWorklist.isEmpty() || !shapeWorklist.isEmpty()
                || !initWorklist.isEmpty() || !instantiateWorklist.isEmpty()) {
            while (!methodWorklist.isEmpty()) {
                processMethodRef(methodWorklist.poll());
            }
            while (!shapeWorklist.isEmpty()) {
                ensureShape(shapeWorklist.poll());
            }
            while (!instantiateWorklist.isEmpty()) {
                markInstantiated(instantiateWorklist.poll());
            }
            while (!initWorklist.isEmpty()) {
                markInitialized(initWorklist.poll());
            }
        }
    }

    /** An instance of the class exists: lower its overrides of the signatures already called on its ancestors. */
    private void markInstantiated(final String internalName) {
        ensureShape(internalName);
        if (!shapedClasses.contains(internalName) || !instantiated.add(internalName)) {
            return;
        }
        context = "new " + internalName;
        queueInit(internalName);
        final ClassNode classNode = loadedClassNodes.get(internalName);
        if (classNode == null) {
            // A Nabu-source class: its own overrides are compiled from source.
            return;
        }
        // Direction (a): the class can declare overrides of signatures that
        // were already registered against an ancestor, also over several
        // hops (an interface call on java.util.List while this class is
        // ArrayList, with AbstractList/AbstractCollection in between). The
        // class itself counts too: calls on it so far only lowered
        // declarations (see dispatchOnly).
        final Set<String> selfAndAncestors = transitiveAncestors(classNode);
        selfAndAncestors.add(internalName);
        for (final String ancestor : selfAndAncestors) {
            final Set<String> sigs = virtualSignatures.get(ancestor);
            if (sigs == null) {
                continue;
            }
            for (final String sig : sigs) {
                queueOverrideIfDeclared(internalName, classNode, sig);
            }
        }
    }

    /** The class is initialized: lower its {@code <clinit>}, after its superclass's (JLS 12.4.2). */
    private void markInitialized(final String internalName) {
        ensureShape(internalName);
        if (!shapedClasses.contains(internalName) || !initialized.add(internalName)) {
            return;
        }
        context = "init " + internalName;
        final ClassNode classNode = loadedClassNodes.get(internalName);
        final IRBuilder builder = shapeBuilders.get(internalName);
        if (classNode == null || builder == null) {
            return;
        }
        if (classNode.superName != null) {
            queueInit(classNode.superName);
        }
        lowerClinitIfPresent(builder, internalName.replace('/', '.'), classNode);
    }

    /**
     * Maakt (idempotent) de "vorm" van een klasse aan: laadt de classNode,
     * registreert super/interfaces/velden als IRField/IRGlobal (zie taak uit
     * eerdere sessie - static-veld-globals, anders faalt native codegen met
     * "Onbekende global: ..."), lowert {@code <clinit>} onvoorwaardelijk, en
     * doet de override-propagatie in beide richtingen (zie klassejavadoc).
     */
    private void ensureShape(final String internalName) {
        if (shapedClasses.contains(internalName) || notFound.contains(internalName)) {
            return;
        }
        if (RUNTIME_PROVIDED.contains(internalName)) {
            // Grens van de sluiting: instanties van deze klasse maakt de
            // C-runtime, in zijn eigen representatie. Aanroepen blijven
            // externe symbolen die de runtime (of een stub) levert.
            notFound.add(internalName);
            return;
        }
        final String qualifiedName = internalName.replace('/', '.');
        if (alreadyCompiledQualifiedNames.contains(qualifiedName)) {
            shapedClasses.add(internalName);
            return;
        }

        final ClassNode classNode = loadClassNode(internalName);
        if (classNode == null) {
            notFound.add(internalName);
            return;
        }
        shapedClasses.add(internalName);
        if (ContinuationBridge.CONTINUATION.equals(internalName)) {
            // The C runtime starts the body of a continuation through the bridge.
            ensureShape(ContinuationBridge.CLASS);
            queueInit(ContinuationBridge.CLASS);
            queueMethod(new MethodRef(ContinuationBridge.CLASS, ContinuationBridge.ENTER,
                    ContinuationBridge.ENTER_DESC, false));
            queueMethod(new MethodRef(ContinuationBridge.CLASS, ContinuationBridge.CREATE,
                    ContinuationBridge.CREATE_DESC, false));
            queueMethod(new MethodRef(ContinuationBridge.CLASS, ContinuationBridge.START_ROOT,
                    ContinuationBridge.START_ROOT_DESC, false));
            queueInstantiate(ContinuationBridge.CLASS);
        }
        if (InterruptBridge.INTERRUPTIBLE.equals(internalName)) {
            // Thread.interrupt in the C runtime closes the channel a thread is blocked on, through the bridge.
            ensureShape(InterruptBridge.CLASS);
            queueInit(InterruptBridge.CLASS);
            queueMethod(new MethodRef(InterruptBridge.CLASS, InterruptBridge.INTERRUPT,
                    InterruptBridge.INTERRUPT_DESC, false));
        }
        classesShaped++;
        if (classesShaped % 50 == 0) {
            System.err.println("[BytecodeReachability] " + classesShaped + " classes shaped, "
                    + methodsLowered + " methods lowered, worklist: " + shapeWorklist.size()
                    + " shapes + " + methodWorklist.size() + " methods remaining, last: " + qualifiedName);
        }

        // "static" of a nested class is only in the InnerClasses attribute, not in the access flags of the class file;
        // Class.getModifiers() (Spring's ClassUtils.isInnerClass) needs it.
        int effectiveAccess = classNode.access;
        if (classNode.innerClasses != null) {
            for (final org.objectweb.asm.tree.InnerClassNode inner : classNode.innerClasses) {
                if (inner.name.equals(classNode.name)) {
                    effectiveAccess |= inner.access & Opcodes.ACC_STATIC;
                    break;
                }
            }
        }
        final long classFlags = AccessFlags.toNabuFlags(effectiveAccess);
        final var builder = new IRBuilder(classFlags, qualifiedName);
        shapeBuilders.put(internalName, builder);
        // build() geeft steeds hetzelfde (muterende) IRModule-object terug.
        builder.build().setBytecodeAnnotations(irAnnotations(classNode.visibleAnnotations));
        builder.build().setGenericSignature(classNode.signature);

        if (classNode.superName != null) {
            builder.superType(new IRType.Ptr(IRType.I8, "L" + classNode.superName + ";"));
            shapeWorklist.add(classNode.superName);
            directSubtypes.computeIfAbsent(classNode.superName, k -> new HashSet<>()).add(internalName);
        }
        if (!classNode.interfaces.isEmpty()) {
            final List<IRType> ifaceTypes = new ArrayList<>();
            for (final String itf : classNode.interfaces) {
                ifaceTypes.add(new IRType.Ptr(IRType.I8, "L" + itf + ";"));
                shapeWorklist.add(itf);
                directSubtypes.computeIfAbsent(itf, k -> new HashSet<>()).add(internalName);
            }
            builder.interfaces(ifaceTypes);
        }

        // Elk veld (static of instance) - struct-layout/metadata, en voor
        // static velden bovendien een IRGlobal onder EXACT de key die
        // emitFieldInsn's GETSTATIC/PUTSTATIC-lowering verwacht.
        for (final FieldNode fieldNode : classNode.fields) {
            final long fieldFlags = AccessFlags.toNabuFieldFlags(fieldNode.access);
            final boolean isStatic = (fieldNode.access & Opcodes.ACC_STATIC) != 0;
            final IRType fieldType = DescriptorMapper.mapType(Type.getType(fieldNode.desc));

            final IRField field = IRField.field(fieldFlags, fieldNode.name, fieldType, null);
            field.setBytecodeAnnotations(irAnnotations(fieldNode.visibleAnnotations));
            field.setGenericSignature(fieldNode.signature);
            builder.field(field);

            if (isStatic) {
                final IRType ownerType = new IRType.Ptr(IRType.I8, "L" + classNode.name + ";");
                builder.declareGlobal(qualifiedName + "_" + fieldNode.name, fieldType,
                        constantValue(fieldNode.value, fieldType), ownerType, true);
            }
        }

        for (final String ancestor : transitiveAncestors(classNode)) {
            transitiveSubtypes.computeIfAbsent(ancestor, k -> new HashSet<>()).add(internalName);
        }

        // Overrides (direction (a)) follow in markInstantiated, the
        // <clinit> in markInitialized: a class that is only shaped (a
        // field type, a cast, a superclass) needs neither.
    }

    /**
     * De beginwaarde van een statisch veld uit zijn {@code ConstantValue}-
     * attribuut (JVMS 4.7.2). Javac initialiseert zo'n constante niet in
     * {@code <clinit>}; zonder initializer bleef bv. {@code BreakIterator.DONE}
     * 0 in plaats van -1 en liep picocli's {@code TextTable.copy} voorbij het
     * einde ({@code substring(7, -1)}). String-constanten blijven null: een
     * {@code ConstString}-initializer wordt een C-string, geen String-object.
     */
    private static IRValue constantValue(final Object value, final IRType fieldType) {
        if (value instanceof Integer i) {
            return fieldType instanceof IRType.Bool
                    ? new IRValue.ConstBool(i != 0)
                    : new IRValue.ConstInt(i, fieldType);
        }
        if (value instanceof Long l) {
            return new IRValue.ConstInt(l, fieldType);
        }
        if (value instanceof Float f) {
            return new IRValue.ConstFloat(f, fieldType);
        }
        if (value instanceof Double d) {
            return new IRValue.ConstFloat(d, fieldType);
        }
        return null;
    }

    /**
     * Transitieve voorouders (superklasse-keten + alle interfaces, en hun
     * eigen voorouders) van {@code classNode} - leest alleen classNode's via
     * de (cachende) classLoader, zonder ze te "vormen"/loweren.
     */
    private Set<String> transitiveAncestors(final ClassNode classNode) {
        final Set<String> result = new HashSet<>();
        final Deque<String> pending = new ArrayDeque<>();
        if (classNode.superName != null) {
            pending.add(classNode.superName);
        }
        pending.addAll(classNode.interfaces);
        while (!pending.isEmpty()) {
            final String next = pending.poll();
            if (!result.add(next)) {
                continue;
            }
            final ClassNode ancestorNode = loadClassNode(next);
            if (ancestorNode == null) {
                continue;
            }
            if (ancestorNode.superName != null) {
                pending.add(ancestorNode.superName);
            }
            pending.addAll(ancestorNode.interfaces);
        }
        return result;
    }

    private void queueOverrideIfDeclared(final String internalName,
                                         final ClassNode classNode,
                                         final String nameAndDesc) {
        final int sep = nameAndDesc.indexOf('#');
        final String name = nameAndDesc.substring(0, sep);
        final String desc = nameAndDesc.substring(sep + 1);
        // Ook een implementatie die de klasse erft van een superklasse die de
        // interface zelf niet implementeert: LinkedHashMap$LinkedKeyIterator
        // implementeert Iterator, maar hasNext() staat in de abstracte
        // LinkedHashIterator. Zonder die te loweren wees de itable naar de
        // abstracte Iterator.hasNext en leek elke LinkedHashSet leeg.
        for (ClassNode node = classNode; node != null;
             node = node.superName != null ? loadClassNode(node.superName) : null) {
            for (final MethodNode m : node.methods) {
                if (m.name.equals(name) && m.desc.equals(desc)) {
                    if (node == classNode || (m.access & org.objectweb.asm.Opcodes.ACC_ABSTRACT) == 0) {
                        queueMethod(new MethodRef(internalName, name, desc, true));
                        if ((m.access & org.objectweb.asm.Opcodes.ACC_ABSTRACT) == 0) {
                            return;
                        }
                    }
                    break;
                }
            }
        }
        // No implementation in the class chain: a default method of an interface the class implements. A call on
        // ServiceRegistry.close() (abstract) is answered by ServiceRegistryImplementor.close(), a default method of
        // a sub-interface; without lowering that one the itable slot pointed at the body-less abstract method.
        for (final String ancestor : transitiveAncestors(classNode)) {
            final ClassNode itf = loadClassNode(ancestor);
            if (itf == null || (itf.access & org.objectweb.asm.Opcodes.ACC_INTERFACE) == 0) {
                continue;
            }
            for (final MethodNode m : itf.methods) {
                if (m.name.equals(name) && m.desc.equals(desc)
                        && (m.access & (org.objectweb.asm.Opcodes.ACC_ABSTRACT | org.objectweb.asm.Opcodes.ACC_STATIC
                        | org.objectweb.asm.Opcodes.ACC_PRIVATE)) == 0) {
                    queueMethod(new MethodRef(ancestor, name, desc, true));
                }
            }
        }
    }

    private void lowerClinitIfPresent(final IRBuilder builder, final String qualifiedName, final ClassNode classNode) {
        // Een enum krijgt ook zijn values(): Enum.valueOf loopt via de runtime
        // (Class is VM-gebonden), die de constanten met values() opvraagt
        // (nabu_enum_table). Wordt values() nergens direct aangeroepen, dan
        // faalde valueOf (LocaleProviderAdapter$Type.valueOf("FALLBACK")).
        if ((classNode.access & org.objectweb.asm.Opcodes.ACC_ENUM) != 0) {
            final String valuesDesc = "()[L" + classNode.name + ";";
            for (final MethodNode m : classNode.methods) {
                if ("values".equals(m.name) && valuesDesc.equals(m.desc)
                        && (m.access & org.objectweb.asm.Opcodes.ACC_STATIC) != 0) {
                    queueMethod(new MethodRef(classNode.name, m.name, m.desc, false));
                }
            }
        }
        for (final MethodNode m : classNode.methods) {
            if ("<clinit>".equals(m.name)) {
                // Als gelowered registreren: de worklist (bv. de val-terug op
                // "alle methodes" van een seed zonder source-aanroepen) loweerde
                // hem anders nog eens, en de twee gelijknamige functies werden
                // overloads waarvan de .clinit.once-bewaking een stub koos.
                if (loweredMethods.add(classNode.name + "#" + m.name + "#" + m.desc)) {
                    lowerOne(builder, qualifiedName, classNode, m);
                }
                return;
            }
        }
    }

    private void processMethodRef(final MethodRef ref) {
        ensureShape(ref.ownerInternalName());
        if (notFound.contains(ref.ownerInternalName())) {
            noteMethod(ref.ownerInternalName(), ref.name(), missingClassKind(ref.ownerInternalName()),
                    methodNode(ref.ownerInternalName(), ref.name(), ref.desc()));
            return;
        }

        // Zoek de klasse die de methode daadwerkelijk IMPLEMENTEERT (kan een
        // voorouder zijn als ref.ownerInternalName() de methode overerft
        // zonder te overriden) - exact dezelfde hiërarchie-zoekstrategie als
        // ClassLayouts.resolveFunction gebruikt voor de native backend.
        String declaringInternal = ref.ownerInternalName();
        ClassNode declaringNode = loadClassNode(declaringInternal);
        final List<MethodNode> matches = new ArrayList<>();
        while (declaringNode != null) {
            if (alreadyCompiledQualifiedNames.contains(declaringInternal.replace('/', '.'))) {
                // De keten loopt hier de Nabu-source-wereld binnen (bv. een
                // JCL-stub die handmatig als Nabu-source bestaat, niet als
                // bytecode gelowered moet worden) - de implementatie bestaat
                // al onder Nabu's eigen naamconventie, niets hier te loweren.
                declaringNode = null;
                break;
            }
            matches.clear();
            for (final MethodNode m : declaringNode.methods) {
                if (!m.name.equals(ref.name())) {
                    continue;
                }
                if (ref.desc() == null || m.desc.equals(ref.desc())) {
                    matches.add(m);
                }
            }
            if (!matches.isEmpty()) {
                break;
            }
            declaringInternal = declaringNode.superName;
            declaringNode = declaringInternal != null ? loadClassNode(declaringInternal) : null;
        }

        if (matches.isEmpty()) {
            // Niet in de super-klasse-keten: een default-methode van een
            // (super-)interface, bv. `Checksum.update(byte[])` aangeroepen op
            // een CRC32-subklasse. Zonder die te loweren bestaat de methode
            // nergens en bindt de aanroep aan een naamgenoot met een ander
            // parameterprofiel.
            final Deque<String> pending = new ArrayDeque<>();
            final Set<String> seen = new HashSet<>();
            for (String current = ref.ownerInternalName(); current != null; ) {
                final ClassNode node = loadClassNode(current);
                if (node == null || !seen.add(current)) break;
                if (node.interfaces != null) pending.addAll(node.interfaces);
                current = node.superName;
            }
            // Every super-interface that declares the method. JVMS 5.4.3.3: the method is the maximally specific one,
            // and a default method wins from an abstract declaration (a sub-interface can implement what its
            // super-interface leaves abstract, reached by another path of the hierarchy).
            final Map<String, ClassNode> declaring = new java.util.LinkedHashMap<>();
            final Map<String, List<MethodNode>> declared = new HashMap<>();
            while (!pending.isEmpty()) {
                final String itf = pending.poll();
                if (!seen.add(itf)
                        || alreadyCompiledQualifiedNames.contains(itf.replace('/', '.'))) {
                    continue;
                }
                final ClassNode node = loadClassNode(itf);
                if (node == null) continue;
                final List<MethodNode> found = new ArrayList<>();
                for (final MethodNode m : node.methods) {
                    if (m.name.equals(ref.name())
                            && (ref.desc() == null || m.desc.equals(ref.desc()))) {
                        found.add(m);
                    }
                }
                if (!found.isEmpty()) {
                    declaring.put(itf, node);
                    declared.put(itf, found);
                }
                if (node.interfaces != null) {
                    pending.addAll(node.interfaces);
                }
            }
            String chosen = null;
            for (final String itf : declaring.keySet()) {
                final boolean hasBody = declared.get(itf).stream().anyMatch(m -> (m.access & Opcodes.ACC_ABSTRACT) == 0);
                if (!hasBody) {
                    continue;
                }
                boolean overridden = false;
                for (final String other : declaring.keySet()) {
                    if (!other.equals(itf)
                            && declared.get(other).stream().anyMatch(m -> (m.access & Opcodes.ACC_ABSTRACT) == 0)
                            && interfaceExtends(other, itf)) {
                        overridden = true;
                        break;
                    }
                }
                if (!overridden) {
                    chosen = itf;
                    break;
                }
            }
            if (chosen == null && !declaring.isEmpty()) {
                chosen = declaring.keySet().iterator().next();
            }
            if (chosen != null) {
                matches.addAll(declared.get(chosen));
                declaringInternal = chosen;
                declaringNode = declaring.get(chosen);
            }
        }

        if (matches.isEmpty()) {
            // Niet gevonden (bv. interface-default elders, of een methode
            // die alleen via een subklasse-override bestaat) - niets te
            // loweren hier; als het een echte bug is meldt de latere
            // link-fase een ontbrekend symbool.
            noteMethod(ref.ownerInternalName(), ref.name(), ClosureInfo.Kind.MISSING,
                    methodNode(ref.ownerInternalName(), ref.name(), ref.desc()));
            return;
        }

        ensureShape(declaringInternal);
        final IRBuilder declaringBuilder = shapeBuilders.get(declaringInternal);
        if (declaringBuilder == null) {
            return;
        }

        for (final MethodNode match : matches) {
            // Een bridge die alleen het returntype anders maakt (covariante
            // return: `Buffer limit(int)` naast `ByteBuffer limit(int)`) krijgt
            // dezelfde IR-naam en overload-sleutel als zijn doel - de backend
            // sleutelt op naam + parameters. Beide bodies belandden dan in één
            // LLVM-functie; de bridge kwam eerst en riep virtueel zichzelf aan.
            // De vtable heeft hem niet nodig (override-matching negeert het
            // returntype), dus het doel loweren in plaats van de bridge.
            final MethodNode bridgeTarget = returnOnlyBridgeTarget(declaringNode, match);
            final MethodNode m = bridgeTarget != null ? bridgeTarget : match;
            final String key = declaringInternal + "#" + m.name + "#" + m.desc;
            final String node = methodNode(declaringInternal, m.name, m.desc);
            final String refNode = methodNode(ref.ownerInternalName(), ref.name(), ref.desc());
            if (!node.equals(refNode)) {
                why.putIfAbsent(node, refNode);
            }
            context = node;
            final ClosureInfo.Kind kind = kindOf(declaringNode, m);
            noteMethod(declaringInternal, m.name, kind, node);
            noteMethod(ref.ownerInternalName(), m.name, kind, node);
            if (!loweredMethods.contains(key)) {
                if (dispatchOnly(ref, declaringNode, m)) {
                    if (!declarationStubs.containsKey(key)) {
                        declarationStubs.put(key, lowerDeclaration(declaringBuilder,
                                declaringInternal.replace('/', '.'), declaringNode, m));
                    }
                } else {
                    final IRFunction stub = declarationStubs.remove(key);
                    if (stub != null) {
                        declaringBuilder.build().removeFunction(stub);
                    }
                    loweredMethods.add(key);
                    lowerOne(declaringBuilder, declaringInternal.replace('/', '.'), declaringNode, m);
                    methodsLowered++;
                }
            }

            if (ref.virtual()) {
                final String sig = m.name + "#" + m.desc;
                final boolean isNewSignature = virtualSignatures
                        .computeIfAbsent(ref.ownerInternalName(), k -> new HashSet<>())
                        .add(sig);
                if (isNewSignature) {
                    propagateToKnownSubtypes(ref.ownerInternalName(), sig);
                }
            }
        }
    }

    /**
     * What a class without a shape is: not on the class path, as it would be for the JVM, or left out by this build
     * (excluded, or made by the C runtime).
     */
    private ClosureInfo.Kind missingClassKind(final String internalName) {
        return internalName.startsWith("[") || isExcluded(internalName) || RUNTIME_PROVIDED.contains(internalName)
                ? ClosureInfo.Kind.MISSING
                : ClosureInfo.Kind.ABSENT;
    }

    private static void noteMethod(final String owner, final String name, final ClosureInfo.Kind kind,
                                   final String node) {
        final String member = "<init>".equals(name) ? "init" : "<clinit>".equals(name) ? "clinit" : MethodSymbols.symbolName(name);
        ClosureInfo.add(owner.replace('/', '.') + "_" + member, kind, node);
    }

    private static ClosureInfo.Kind kindOf(final ClassNode owner, final MethodNode method) {
        if (("java/lang/invoke/MethodHandle".equals(owner.name) || "java/lang/invoke/VarHandle".equals(owner.name))
                && (method.access & Opcodes.ACC_NATIVE) != 0) {
            return ClosureInfo.Kind.POLYMORPHIC;
        }
        if ((method.access & Opcodes.ACC_NATIVE) != 0) {
            return ClosureInfo.Kind.NATIVE;
        }
        final Set<String> unsupported = UNSUPPORTED.get(owner.name);
        if (unsupported != null && !method.name.startsWith("<")
                && (unsupported.contains("*") || unsupported.contains(method.name))) {
            return ClosureInfo.Kind.UNSUPPORTED;
        }
        return (method.access & Opcodes.ACC_ABSTRACT) != 0 ? ClosureInfo.Kind.ABSTRACT : ClosureInfo.Kind.BODY;
    }

    /** The node and who queued it first, up to a root of the closure. */
    private List<String> callers(final String node) {
        final List<String> chain = new ArrayList<>();
        final Set<String> seen = new HashSet<>();
        for (String next = node; next != null && seen.add(next); next = why.get(next)) {
            chain.add(next);
        }
        return chain;
    }

    /** Whether interface {@code sub} is {@code sup} or extends it, through any path. */
    private boolean interfaceExtends(final String sub, final String sup) {
        if (sub.equals(sup)) {
            return true;
        }
        final ClassNode node = loadClassNode(sub);
        if (node == null || node.interfaces == null) {
            return false;
        }
        for (final String parent : node.interfaces) {
            if (interfaceExtends(parent, sup)) {
                return true;
            }
        }
        return false;
    }

    /** key ("owner#name#desc") -> the body-less declaration lowered by {@link #lowerDeclaration}. */
    private final Map<String, IRFunction> declarationStubs = new HashMap<>();

    /**
     * Whether a virtual call only needs the method's vtable slot, not its
     * body: the receiver's static type is a class without instances, so the
     * call always dispatches to a subclass. An instantiated subclass that
     * inherits this implementation lowers it later (see
     * {@link #markInstantiated}, {@link #propagateToKnownSubtypes}).
     * Interface methods (default methods of lambda objects, which are not
     * tracked as instantiated), private and final methods are always lowered.
     */
    private boolean dispatchOnly(final MethodRef ref, final ClassNode declaringNode, final MethodNode method) {
        return ref.virtual()
                && !instantiated.contains(ref.ownerInternalName())
                && (declaringNode.access & Opcodes.ACC_INTERFACE) == 0
                && (method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL | Opcodes.ACC_STATIC
                        | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) == 0
                && !method.name.startsWith("<");
    }

    /** Lowers {@code method} as an abstract declaration: it gets its vtable slot, its body is not reached. */
    private IRFunction lowerDeclaration(final IRBuilder builder, final String qualifiedName,
                                        final ClassNode classNode, final MethodNode method) {
        final MethodNode declaration = new MethodNode(method.access | Opcodes.ACC_ABSTRACT,
                method.name, method.desc, method.signature, null);
        lowerOne(builder, qualifiedName, classNode, declaration);
        final List<IRFunction> functions = builder.build().functions();
        return functions.get(functions.size() - 1);
    }

    /**
     * Het doel van een bridge-methode die alleen in returntype verschilt: een
     * niet-bridge-methode in dezelfde klasse met dezelfde naam en exact
     * dezelfde parametertypes; anders null (geen bridge, of een generieke
     * bridge met andere parametertypes, die wél nodig is voor dispatch).
     */
    private static MethodNode returnOnlyBridgeTarget(final ClassNode owner, final MethodNode method) {
        if ((method.access & org.objectweb.asm.Opcodes.ACC_BRIDGE) == 0 || owner == null) {
            return null;
        }
        final String params = method.desc.substring(0, method.desc.indexOf(')') + 1);
        for (final MethodNode candidate : owner.methods) {
            if (candidate != method
                    && (candidate.access & org.objectweb.asm.Opcodes.ACC_BRIDGE) == 0
                    && candidate.name.equals(method.name)
                    && candidate.desc.startsWith(params)) {
                return candidate;
            }
        }
        return null;
    }

    /** Richting (b) uit de klassejavadoc: al bereikte subtypes van {@code ancestor} herchecken voor een nieuwe signature. */
    private void propagateToKnownSubtypes(final String ancestor, final String nameAndDesc) {
        for (final String subtype : transitiveSubtypes.getOrDefault(ancestor, Set.of())) {
            if (!instantiated.contains(subtype)) {
                continue;
            }
            final ClassNode subtypeNode = loadedClassNodes.get(subtype);
            if (subtypeNode != null) {
                queueOverrideIfDeclared(subtype, subtypeNode, nameAndDesc);
            }
        }
    }

    private ClassNode loadClassNode(final String internalName) {
        return loadedClassNodes.computeIfAbsent(internalName,
                name -> SynchronizedMethods.apply(loadClassNodeUnlocked(name)));
    }

    /**
     * {@code -Dnabu.reachability.exclude=<prefix>[,<prefix>...]} (the {@code --exclude} option of nabu-native-image):
     * classes whose name starts with one of the prefixes (dots or slashes) are treated as if they are not on the class
     * path. Calls into them become unresolved stubs. For code that the program cannot reach in practice but that the
     * closure cannot rule out, such as the dialects of Hibernate that are not used.
     */
    private final List<String> excludedPrefixes = Arrays.stream(
                    System.getProperty("nabu.reachability.exclude", "").split(","))
            .map(String::trim)
            .filter(prefix -> !prefix.isEmpty())
            .map(prefix -> prefix.replace('.', '/'))
            .toList();

    private boolean isExcluded(final String internalName) {
        for (final String prefix : excludedPrefixes) {
            if (internalName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private ClassNode loadClassNodeUnlocked(final String name) {
        if (!excludedPrefixes.isEmpty() && isExcluded(name)) {
            return null;
        }
        return (BOOTSTRAP_CLASS.equals(name) ? bootstrapClass()
                        : ThreadBridge.CLASS.equals(name) ? ThreadBridge.build()
                        : ContinuationBridge.CLASS.equals(name) ? ContinuationBridge.build()
                        : InterruptBridge.CLASS.equals(name) ? InterruptBridge.build()
                        : EmbeddedResources.CLASS.equals(name) ? EmbeddedResources.build(applicationResources)
                        : FieldUpdaterRewriter.generated(name) != null ? FieldUpdaterRewriter.generated(name)
                        : generatedClasses.containsKey(name) ? generatedClasses.get(name)
                        : name.startsWith(RuntimeCalls.RUNTIME_PACKAGE) ? patchRuntimeClass(EmbeddedResources.runtimeClass(name))
                        : AnnotationAccessors.CLASS.equals(name) ? AnnotationAccessors.build()
                                                : withAnnotationAccessors(loadSubstituted(name)));
    }

    private static boolean containerCounts() {
        try {
            Class.forName("jdk.internal.vm.ThreadContainer", false, Object.class.getClassLoader())
                    .getDeclaredMethod("add", Thread.class);
            return true;
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            return false;
        }
    }

    /**
     * The classes of the runtime package are not substituted; {@code ThreadSupport} calls
     * {@code jdk.internal.vm.ThreadContainer}, which its source cannot name, so those calls are put in here.
     */
    private static ClassNode patchRuntimeClass(final ClassNode classNode) {
        if (classNode == null || !(RuntimeCalls.RUNTIME_PACKAGE + "ThreadSupport").equals(classNode.name)) {
            return classNode;
        }
        final String container = "jdk/internal/vm/ThreadContainer";
        for (final MethodNode m : classNode.methods) {
            final String call = switch (m.name) {
                // Thread.start(ThreadContainer) of the running JDK: add and remove, before JDK 25 onStart and onExit
                case "containerAdd0" -> containerCounts() ? "add" : "onStart";
                case "containerRemove0" -> containerCounts() ? "remove" : "onExit";
                default -> null;
            };
            if (call != null) {
                replaceBody(m, insns -> {
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, container));
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 1));
                    insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, container, call,
                            "(Ljava/lang/Thread;)V", false));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.RETURN));
                });
            } else if ("inheritedMap0".equals(m.name)) {
                final String map = "java/lang/ThreadLocal$ThreadLocalMap";
                replaceBody(m, insns -> {
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, map));
                    insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKESTATIC, "java/lang/ThreadLocal",
                            "createInheritedMap", "(L" + map + ";)L" + map + ";", false));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ARETURN));
                });
            } else if ("containerInherits0".equals(m.name)) {
                replaceBody(m, insns -> {
                    final var no = new org.objectweb.asm.tree.LabelNode();
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, container));
                    insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, container, "owner",
                            "()Ljava/lang/Thread;", false));
                    insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNULL, no));
                    insns.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ALOAD, 0));
                    insns.add(new org.objectweb.asm.tree.TypeInsnNode(Opcodes.CHECKCAST, container));
                    insns.add(new org.objectweb.asm.tree.MethodInsnNode(Opcodes.INVOKEVIRTUAL, container,
                            "scopedValueBindings", "()Ljdk/internal/vm/ScopedValueContainer$BindingsSnapshot;",
                            false));
                    insns.add(new org.objectweb.asm.tree.JumpInsnNode(Opcodes.IFNULL, no));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_1));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                    insns.add(no);
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.ICONST_0));
                    insns.add(new org.objectweb.asm.tree.InsnNode(Opcodes.IRETURN));
                });
            }
        }
        return classNode;
    }

    /** A class from the class path with the substitutions applied; not cached (the rewriters may load nest members). */
    private ClassNode loadSubstituted(final String name) {
        // A class that is being substituted and asked for again (through the super.init of a class that it calls) is
        // given as it is: substituting it again would never end (a StackOverflowError in a Spring Boot hello world).
        if (!substituting.add(name)) {
            return classLoader.load(name);
        }
        try {
            return substitute(classLoader.load(name), this::loadSubstituted);
        } finally {
            substituting.remove(name);
        }
    }

    private final java.util.Set<String> substituting = new java.util.HashSet<>();

    /** Runtime-zichtbare annotaties, voor de reflectie-metadata (zie {@link IRAnnotation}). */
    private static List<IRAnnotation> irAnnotations(final List<AnnotationNode> annotations) {
        if (annotations == null) {
            return List.of();
        }
        final List<IRAnnotation> result = new ArrayList<>();
        for (final AnnotationNode annotation : annotations) {
            result.add(irAnnotation(annotation));
        }
        return result;
    }

    private static IRAnnotation irAnnotation(final AnnotationNode annotation) {
        final Map<String, Object> values = new java.util.LinkedHashMap<>();
        if (annotation.values != null) {
            for (int i = 0; i + 1 < annotation.values.size(); i += 2) {
                values.put((String) annotation.values.get(i), irAnnotationValue(annotation.values.get(i + 1)));
            }
        }
        return new IRAnnotation(Type.getType(annotation.desc).getInternalName(), values);
    }

    private static Object irAnnotationValue(final Object value) {
        if (value instanceof AnnotationNode nested) {
            return irAnnotation(nested);
        }
        if (value instanceof List<?> list) {
            final List<Object> items = new ArrayList<>();
            for (final Object item : list) {
                items.add(irAnnotationValue(item));
            }
            return items;
        }
        return value;
    }

    private ClassNode withAnnotationAccessors(final ClassNode classNode) {
        if (classNode != null) {
            AnnotationAccessors.implementElements(classNode, classLoader::load);
        }
        return classNode;
    }

    /** Wall-clock time spent in BytecodeMethodLowering.lower() (printed with the closure statistics). */
    private long loweringNanos;

    private void lowerOne(final IRBuilder builder,
                          final String qualifiedName,
                          final ClassNode classNode,
                          final MethodNode methodNode) {
        final Set<String> typeRefs = new HashSet<>();
        final Set<MethodRef> methodRefs = new HashSet<>();
        nameDeclaringClasses(methodNode);
        final var lowering = new BytecodeMethodLowering(
                builder, qualifiedName, classNode, methodNode, typeRefs, methodRefs, lambdaNumbers);
        lowering.setDebugMethod(() -> classLoader.debugMethod(classNode.name, methodNode.name, methodNode.desc));
        final int functionsBefore = builder.build().functions().size();
        final long loweringStart = System.nanoTime();
        try {
            lowering.lower();
            loweringNanos += System.nanoTime() - loweringStart;
        } catch (final RuntimeException e) {
            // Zonder deze wrapper verdwijnt de naam van de klasse/methode
            // die daadwerkelijk faalde in een kale stacktrace (bv. een
            // simpele NoSuchElementException diep in de stack-simulatie) -
            // met deze context is elke toekomstige crash meteen
            // herleidbaar tot de exacte bytecode-methode, zonder een
            // extra round-trip nodig te hebben.
            throw new RuntimeException(
                    "Bytecode lowering failed in " + qualifiedName + "." + methodNode.name
                            + methodNode.desc + ": " + e.getMessage(), e);
        }
        // Synthetische lambda-implementatieklassen (zie
        // BytecodeMethodLowering.emitLambdaMetafactoryIndy) horen niet via
        // de worklist geladen te worden (ze bestaan niet op de classpath) -
        // rechtstreeks aan het resultaat toevoegen. (De klasse-brede module
        // van `builder` zelf wordt pas aan het eind van compileClosure() één
        // keer toegevoegd, zie daar.)
        resultModules.addAll(lowering.extraModules());

        // The class-file name, descriptor and annotations, for the reflection
        // metadata of the method.
        final List<IRFunction> functions = builder.build().functions();
        final List<List<IRAnnotation>> parameterAnnotations = new ArrayList<>();
        if (methodNode.visibleTypeAnnotations != null && !methodNode.visibleTypeAnnotations.isEmpty()) {
            // A type-use annotation on a parameter type (jspecify's @Nullable) is reported as an annotation of the
            // parameter: Parameter.getAnnotatedType() of a native executable gets them from there.
            final int count = Type.getArgumentTypes(methodNode.desc).length;
            final List<List<AnnotationNode>> merged = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                final List<AnnotationNode> declared = methodNode.visibleParameterAnnotations != null
                        && i < methodNode.visibleParameterAnnotations.length
                        ? methodNode.visibleParameterAnnotations[i] : null;
                merged.add(declared != null ? new ArrayList<>(declared) : new ArrayList<>());
            }
            for (final org.objectweb.asm.tree.TypeAnnotationNode annotation : methodNode.visibleTypeAnnotations) {
                final org.objectweb.asm.TypeReference reference = new org.objectweb.asm.TypeReference(annotation.typeRef);
                if (reference.getSort() == org.objectweb.asm.TypeReference.METHOD_FORMAL_PARAMETER
                        && annotation.typePath == null && reference.getFormalParameterIndex() < count) {
                    merged.get(reference.getFormalParameterIndex()).add(annotation);
                }
            }
            for (final List<AnnotationNode> annotations : merged) {
                parameterAnnotations.add(irAnnotations(annotations));
            }
        } else if (methodNode.visibleParameterAnnotations != null) {
            for (final List<AnnotationNode> annotations : methodNode.visibleParameterAnnotations) {
                parameterAnnotations.add(irAnnotations(annotations));
            }
        }
        for (int i = functionsBefore; i < functions.size(); i++) {
            functions.get(i).setJvmSignature(methodNode.name, methodNode.desc);
            functions.get(i).setBytecodeAnnotations(irAnnotations(methodNode.visibleAnnotations), parameterAnnotations);
        }

        for (final String typeRef : typeRefs) {
            shapeWorklist.add(typeRef);
        }
        for (final MethodRef methodRef : methodRefs) {
            queueMethod(methodRef);
        }
        queueActiveUses(methodNode);
    }

    /**
     * The class or interface that declares the field as field resolution finds it (JVMS 5.4.3.2): the class
     * itself, then its superinterfaces, then its superclass. A static field can be inherited from an interface
     * constant ({@code AESCrypt.AES_KEYSIZES}); reading it initializes that interface, not the class.
     */
    private String declaringClassOfField(final String internalName, final String name) {
        final ClassNode node = loadClassNode(internalName);
        if (node == null) {
            return null;
        }
        for (final var field : node.fields) {
            if (field.name.equals(name)) {
                return internalName;
            }
        }
        for (final String itf : node.interfaces) {
            final String found = declaringClassOfField(itf, name);
            if (found != null) {
                return found;
            }
        }
        return node.superName != null ? declaringClassOfField(node.superName, name) : null;
    }

    /**
     * Makes every static field access and static method call name the class that declares the member. A subclass can
     * name a member it inherits ({@code Heir.made}), and that initializes only the declaring class (JLS 12.4.1), not
     * the subclass: the lowered code initializes the class that the instruction names.
     */
    private void nameDeclaringClasses(final MethodNode methodNode) {
        for (final var insn : methodNode.instructions) {
            if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field
                    && (field.getOpcode() == Opcodes.GETSTATIC || field.getOpcode() == Opcodes.PUTSTATIC)) {
                final String declaring = declaringClassOfField(field.owner, field.name);
                if (declaring != null) {
                    field.owner = declaring;
                }
            } else if (insn instanceof org.objectweb.asm.tree.MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESTATIC && !call.itf && !call.owner.startsWith("[")) {
                final String declaring = declaringClassOfStaticMethod(call.owner, call.name, call.desc);
                if (declaring != null) {
                    call.owner = declaring;
                }
            }
        }
    }

    /** The class that declares the static method: the class itself or one of its superclasses; null when unknown. */
    private String declaringClassOfStaticMethod(final String internalName, final String name, final String desc) {
        ClassNode node = loadClassNode(internalName);
        while (node != null) {
            for (final MethodNode method : node.methods) {
                if (method.name.equals(name) && method.desc.equals(desc)) {
                    return node.name;
                }
            }
            node = node.superName != null ? loadClassNode(node.superName) : null;
        }
        return null;
    }

    /** Instantiations and initializations (JLS 12.4.1) in a lowered method. */
    private void queueActiveUses(final MethodNode methodNode) {
        // A constructor call without a NEW of its own in this method is a super(..) or this(..) call: the object
        // being built is an instance of the subclass, which is queued where it is created, not of the superclass.
        int pendingNew = 0;
        for (final var insn : methodNode.instructions) {
            switch (insn.getOpcode()) {
                case Opcodes.NEW -> {
                    pendingNew++;
                    queueInstantiate(((org.objectweb.asm.tree.TypeInsnNode) insn).desc);
                }
                case Opcodes.GETSTATIC, Opcodes.PUTSTATIC -> {
                    final var field = (org.objectweb.asm.tree.FieldInsnNode) insn;
                    queueInit(field.owner);
                    final String declaring = declaringClassOfField(field.owner, field.name);
                    if (declaring != null && !declaring.equals(field.owner)) {
                        queueInit(declaring);
                    }
                }
                case Opcodes.INVOKESTATIC -> {
                    final String owner = ((org.objectweb.asm.tree.MethodInsnNode) insn).owner;
                    if (!owner.startsWith("[")) {
                        queueInit(owner);
                    }
                }
                case Opcodes.INVOKESPECIAL -> {
                    final var mi = (org.objectweb.asm.tree.MethodInsnNode) insn;
                    if (!mi.owner.startsWith("[")) {
                        queueMethod(new MethodRef(mi.owner, mi.name, mi.desc, false));
                        if ("<init>".equals(mi.name)) {
                            if (pendingNew > 0) {
                                pendingNew--;
                                queueInstantiate(mi.owner);
                            }
                        }
                    }
                }
                case Opcodes.INVOKEDYNAMIC -> {
                    // A constructor reference (FindSink.OfRef::new) creates its class in the synthesized lambda,
                    // which has no NEW instruction of its own to scan: without this the class has no instance as
                    // far as the closure knows, and the methods it inherits (FindSink.accept) are never lowered.
                    for (final Object arg : ((org.objectweb.asm.tree.InvokeDynamicInsnNode) insn).bsmArgs) {
                        if (arg instanceof org.objectweb.asm.Handle handle
                                && handle.getTag() == Opcodes.H_NEWINVOKESPECIAL) {
                            queueInstantiate(handle.getOwner());
                        }
                    }
                }
                default -> {
                }
            }
        }
    }
}
