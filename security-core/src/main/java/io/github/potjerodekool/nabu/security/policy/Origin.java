package io.github.potjerodekool.nabu.security.policy;

import java.nio.file.Path;

/**
 * Where a setting comes from.
 *
 * @param layer the name of the layer, for example {@code organization policy} or {@code Nabu defaults}
 * @param file  the file, or null for the defaults
 * @param line  the line in the file (1 or more), or 0 if it is not known
 */
public record Origin(String layer, Path file, int line) {

    @Override
    public String toString() {
        if (file == null) {
            return layer;
        }
        return layer + " (" + file + (line > 0 ? ":" + line : "") + ")";
    }
}
