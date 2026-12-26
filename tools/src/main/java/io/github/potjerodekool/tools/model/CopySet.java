package io.github.potjerodekool.tools.model;

import java.util.List;

/**
 * A {@code [[copy]]} entry of a module: files that go into the jar under a directory of their own.
 *
 * @param from    the directory, relative to the module
 * @param into    the directory in the jar
 * @param include glob patterns, relative to {@code from}, of the files that are copied
 */
public record CopySet(String from, String into, List<String> include) {
}
