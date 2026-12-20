package io.github.potjerodekool.nabu.compiler.backend.bytecode.runtime;

import java.nio.file.DirectoryStream;
import java.nio.file.Path;

/** The filter of a directory stream without one. A class, as runtime code has no lambdas. */
public final class AcceptAllPaths implements DirectoryStream.Filter<Path> {

    @Override
    public boolean accept(final Path entry) {
        return true;
    }
}
