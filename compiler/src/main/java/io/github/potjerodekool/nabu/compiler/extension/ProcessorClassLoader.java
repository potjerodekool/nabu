package io.github.potjerodekool.nabu.compiler.extension;

import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;

/**
 * The class loader of the annotation processors. Like any {@link URLClassLoader} it asks its parent first, and its parent is the class path of Nabu itself, so a library that Nabu
 * has (and a processor brings its own copy of) would be the copy of Nabu, not the one that the processor was locked to. For the packages in {@link #OWN_FIRST} the jars of the
 * processor come first; a processor that does not bring them gets those of Nabu, as before.
 * <p>
 * Bouncy Castle is in the list because Nabu uses it to check signatures (#289) and a processor that signs, encrypts or reads keys brings its own version, which may differ
 * in what it offers and in the providers that it registers. The check of Nabu itself runs in the loader of Nabu and never sees the copy of a processor.
 */
public final class ProcessorClassLoader extends URLClassLoader {

    /** Class name prefixes that are loaded from the jars of the processor when they are there. */
    public static final List<String> OWN_FIRST = List.of("org.bouncycastle.");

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
