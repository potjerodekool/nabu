package io.github.potjerodekool.nabu.compiler.extension;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * The class loader of the annotation processors. Like any {@link URLClassLoader} it asks its parent first, and its parent is the class path of Nabu itself, so a library that Nabu
 * has (and a processor brings its own copy of) would be the copy of Nabu, not the one that the processor was locked to. For the packages in {@link #OWN_FIRST} the jars of the
 * processor come first; a processor that does not bring them gets those of Nabu, as before.
 * <p>
 * ASM is in the list because Nabu reads and writes class files with it, and processors that inspect or rewrite classes (Dagger, MapStruct, Immutables and others, with or without a
 * relocated copy) bring the version that they were tested with; ASM versions differ in the class file versions they accept, so the copy of Nabu may be too old or too new for them.
 * A processor that brings {@code asm} and not the other ASM jars that it uses ({@code asm-tree}, {@code asm-commons}) would mix the two copies; its own dependencies say which it needs.
 * <p>
 * Bouncy Castle is in the list because Nabu uses it to check signatures (#289) and a processor that signs, encrypts or reads keys brings its own version, which may differ
 * in what it offers and in the providers that it registers. The check of Nabu itself runs in the loader of Nabu and never sees the copy of a processor.
 */
public final class ProcessorClassLoader extends URLClassLoader {

    /** Class name prefixes that are loaded from the jars of the processor when they are there. */
    public static final List<String> OWN_FIRST = List.of("org.bouncycastle.", "org.objectweb.asm.");

    static {
        ClassLoader.registerAsParallelCapable();
    }

    public ProcessorClassLoader(final URL[] urls, final ClassLoader parent) {
        super(urls, parent);
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        if (OWN_FIRST.stream().noneMatch(name::startsWith)) {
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
