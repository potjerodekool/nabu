package io.github.potjerodekool.nabu.compiler.extension;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * The class loader of the annotation processors. Like any {@link URLClassLoader} it asks its parent first, and its parent is the class path of Nabu itself, so a library that Nabu
 * has (ASM, ANTLR, Bouncy Castle, picocli, ...) and that a processor brings its own copy of would be the copy of Nabu, not the version that the processor was locked to. Processors
 * that read or rewrite classes, or sign, or parse, bring the version that they were tested with, and the copy of Nabu may be too old or too new for them.
 * <p>
 * So for every class that is <b>not</b> in {@link #SHARED} the jars of the processor come first, as under Maven or Gradle; a processor that does not bring a library gets that of
 * Nabu, as before. {@link #SHARED} is what the processor and Nabu must see as one class, because they hand each other objects of it: the JDK (including the annotation processing
 * and the model API, which are part of it) and Nabu's own API. Resources and services are still parent-first.
 * <p>
 * A processor that brings {@code asm} and not the other ASM jars that it uses ({@code asm-tree}, {@code asm-commons}) would mix its ASM with that of Nabu; its own dependencies
 * say what it needs, as under Maven. The check of signatures in Nabu itself runs in the loader of Nabu and never sees the copy of a processor.
 * <p>
 * Not used for plug-ins ({@code PluginClassLoader}): they are handed ASM objects by the compiler and must share its copy.
 */
public final class ProcessorClassLoader extends URLClassLoader {

    /**
     * Class name prefixes that are always the parent's, when it has them: the JDK, and the API that Nabu and a processor exchange objects through (everything of
     * {@code io.github.potjerodekool}, the compiler and its API).
     */
    public static final List<String> SHARED = List.of("java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml.", "org.ietf.", "io.github.potjerodekool.");

    static {
        ClassLoader.registerAsParallelCapable();
    }

    public ProcessorClassLoader(final URL[] urls, final ClassLoader parent) {
        super(urls, parent);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        if (SHARED.stream().anyMatch(name::startsWith)) {
            return super.loadClass(name, resolve);
        }
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                try {
                    loaded = findClass(name);
                } catch (final ClassNotFoundException e) {
                    return super.loadClass(name, resolve);
                }
            }
            if (resolve) {
                resolveClass(loaded);
            }
            return loaded;
        }
    }
}
