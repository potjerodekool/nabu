package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.compiler.extension.ProcessorClassLoader;

import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaFileManager;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Path;
import java.util.List;

/**
 * The file manager of the JDK compiler, with one change: the class loader of the annotation processors is a {@link ProcessorClassLoader}, which takes Bouncy Castle from the jars
 * of the processor before the one of Nabu (see there). Everything else is the file manager that the JDK gives.
 */
final class ProcessorLoaderFileManager extends ForwardingJavaFileManager<StandardJavaFileManager> {

    private final List<Path> processorPath;

    ProcessorLoaderFileManager(final StandardJavaFileManager delegate, final List<Path> processorPath) {
        super(delegate);
        this.processorPath = List.copyOf(processorPath);
    }

    @Override
    public ClassLoader getClassLoader(final JavaFileManager.Location location) {
        if (location != StandardLocation.ANNOTATION_PROCESSOR_PATH || processorPath.isEmpty()) {
            return super.getClassLoader(location);
        }
        final var urls = new URL[processorPath.size()];
        try {
            for (int i = 0; i < urls.length; i++) {
                urls[i] = processorPath.get(i).toUri().toURL();
            }
        } catch (final IOException e) {
            throw new IllegalStateException("annotation processor path: " + e.getMessage(), e);
        }
        return new ProcessorClassLoader(urls, ProcessorLoaderFileManager.class.getClassLoader());
    }
}
