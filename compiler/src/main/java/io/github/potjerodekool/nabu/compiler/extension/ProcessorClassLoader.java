package io.github.potjerodekool.nabu.compiler.extension;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.Enumeration;
import java.util.List;

/**
 * The class loader of the annotation processors. Like any {@link URLClassLoader} it asks its parent first, and its parent is the class path of Nabu itself, so a library that Nabu
 * has (ASM, ANTLR, Bouncy Castle, picocli, ...) and that a processor brings its own copy of would be the copy of Nabu, not the version that the processor was locked to. Processors
 * that read or rewrite classes, or sign, or parse, bring the version that they were tested with, and the copy of Nabu may be too old or too new for them.
 * <p>
 * So for every class that is <b>not</b> in {@link #SHARED} the jars of the processor come first, as under Maven or Gradle; a processor that does not bring a library gets that of
 * Nabu, as before. {@link #SHARED} is what the processor and Nabu must see as one class, because they hand each other objects of it: the JDK (including the annotation processing
 * and the model API, which are part of it) and Nabu's own API.
 * <p>
 * Resources follow the classes: a resource that the jars of the processor have (a property file, the class file of one of its libraries, the {@code META-INF/services} file of a library
 * that it brings) is theirs alone, and that of Nabu is not listed next to it, so that a library finds its own configuration and providers. A resource that they do not have, and every
 * resource of the shared names, is looked up as before: in the parent first. That includes the service files of the shared interfaces, so {@code javax.annotation.processing.Processor}
 * keeps listing the processors of both, in the same order as before.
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

    /** True for the class or resource names that are the parent's: the JDK and the API of Nabu, also as the interface of a {@code META-INF/services} file. */
    static boolean isShared(final String className) {
        return SHARED.stream().anyMatch(className::startsWith);
    }

    private static boolean sharedResource(final String name) {
        final var service = name.startsWith("META-INF/services/") ? name.substring("META-INF/services/".length()) : name.replace('/', '.');
        return isShared(service);
    }

    @Override
    public URL getResource(final String name) {
        if (sharedResource(name)) {
            return super.getResource(name);
        }
        final var own = findResource(name);
        return own != null ? own : super.getResource(name);
    }

    @Override
    public Enumeration<URL> getResources(final String name) throws IOException {
        if (sharedResource(name)) {
            return super.getResources(name);
        }
        final var own = findResources(name);
        return own.hasMoreElements() ? own : super.getResources(name);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        if (isShared(name)) {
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
