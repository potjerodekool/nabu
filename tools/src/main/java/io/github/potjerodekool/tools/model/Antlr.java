package io.github.potjerodekool.tools.model;

import java.util.List;

/**
 * The {@code [antlr]} table of a module.
 *
 * @param version the version of {@code org.antlr:antlr4}, the generator
 * @param sources the directories with the {@code .g4} files, relative to the module
 * @param visitor whether a visitor is generated besides the listener
 */
public record Antlr(String version, List<String> sources, boolean visitor) {
}
