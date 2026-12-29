package io.github.potjerodekool.nabu.tools;

import java.util.List;

public record CompilerOption(String optionName) {

    public static final CompilerOption SOURCE_PATH = new CompilerOption("--source-path");
    public static final CompilerOption MODULE_SOURCE_PATH = new CompilerOption("--module-source-path");
    public static final CompilerOption CLASS_PATH = new CompilerOption("--class-path");
    public static final CompilerOption SYSTEM = new CompilerOption("--system");
    public static final CompilerOption TARGET_VERSION = new CompilerOption("--target");
    /**
     * The Java version for the language level and the class file version (17 up to 25). A language feature of a newer
     * version is an error in the Java and Nabu sources that are compiled. Cannot be combined with {@code --target}.
     */
    public static final CompilerOption RELEASE = new CompilerOption("--release");
    public static final CompilerOption SOURCE_OUTPUT = new CompilerOption("-s");
    public static final CompilerOption CLASS_OUTPUT = new CompilerOption("-d");
    public static final CompilerOption ANNOTATION_PROCESSOR_PATH = new CompilerOption("--processor-path");
    public static final CompilerOption ANNOTATION_PROCESSOR_MODULE_PATH = new CompilerOption("--processor-module-path");
    /**
     * The compiler plugins of the project: jars separated by the path separator. Every jar with a {@code plugin.xml} is a plugin, the
     * others are its libraries; they share one class loader. A plugin here wins over one with the same id on the class path of Nabu
     * or in {@code ~/.nabu/plugins}. A jar that is missing or cannot be read stops the compilation.
     */
    public static final CompilerOption PLUGIN_PATH = new CompilerOption("--plugin-path");
    public static final CompilerOption BACKEND = new CompilerOption("--backend");
    public static final CompilerOption GC = new CompilerOption("--gc");
    public static final CompilerOption OPT = new CompilerOption("--opt");
    /**
     * "true": emit full debug info (DWARF) for the native backend. Off by default: the executable and the object files
     * stay much smaller. Stack traces keep the method names (the symbol table) and the file and line of the program's
     * own source (the backend's line tables) either way.
     */
    public static final CompilerOption DEBUG = new CompilerOption("--debug");
    public static final CompilerOption INCREMENTAL = new CompilerOption("--incremental");
    public static final CompilerOption BYTECODE_JDK_HOME = new CompilerOption("--bytecode-jdk-home");
    /** The class with the {@code main} method of a program that comes from jars (a name with dots). */
    public static final CompilerOption MAIN_CLASS = new CompilerOption("--main-class");
    /** The name of the executable, without extension. */
    public static final CompilerOption IMAGE_NAME = new CompilerOption("--image-name");
    /**
     * "true": the sources of a LanguageSupport (Java, Kotlin) are compiled too. By default they are only read, for their
     * symbols (a .nabu file can use them), and compiling them is left to their own compiler (javac).
     */
    public static final CompilerOption COMPILE_LANGUAGE_SUPPORT = new CompilerOption("--compile-language-support");

    public static final List<CompilerOption> COMPILER_OPTIONS = List.of(
            SOURCE_PATH,
            MODULE_SOURCE_PATH,
            CLASS_PATH,
            SYSTEM,
            TARGET_VERSION,
            RELEASE,
            SOURCE_OUTPUT,
            CLASS_OUTPUT,
            ANNOTATION_PROCESSOR_PATH,
            ANNOTATION_PROCESSOR_MODULE_PATH,
            PLUGIN_PATH,
            BACKEND,
            GC,
            OPT,
            DEBUG,
            INCREMENTAL,
            BYTECODE_JDK_HOME,
            MAIN_CLASS,
            IMAGE_NAME,
            COMPILE_LANGUAGE_SUPPORT
    );

    public static final List<CompilerOption> INCREMENTAL_FINGERPRINT_OPTIONS = List.of(
            SOURCE_PATH,
            MODULE_SOURCE_PATH,
            CLASS_PATH,
            SYSTEM,
            TARGET_VERSION,
            RELEASE,
            SOURCE_OUTPUT,
            CLASS_OUTPUT,
            ANNOTATION_PROCESSOR_PATH,
            ANNOTATION_PROCESSOR_MODULE_PATH,
            PLUGIN_PATH,
            BACKEND,
            GC,
            OPT,
            DEBUG,
            MAIN_CLASS,
            IMAGE_NAME,
            COMPILE_LANGUAGE_SUPPORT
    );

    @Override
    public String optionName() {
        return optionName;
    }

    @Override
    public boolean equals(final Object obj) {
        return obj instanceof CompilerOption(String name)
                && optionName.equals(name);
    }
}
