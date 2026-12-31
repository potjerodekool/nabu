package io.github.potjerodekool.nabu.security.remediation;

import java.nio.file.Path;
import java.util.List;

/**
 * What {@code nabu security fix} would do.
 *
 * @param changes the versions that can be changed, one per line of a file
 * @param manual  what has to be done by hand, and why
 */
public record FixPlan(List<Change> changes, List<String> manual) {

    /** How far a new version is from the old one, by the first and second number. */
    public enum Level {
        PATCH, MINOR, MAJOR
    }

    /**
     * @param file       the module.toml or project.toml
     * @param line       the number of the line, counted from 1
     * @param before     the line as it is
     * @param after      the line with the new version
     * @param artifact   {@code group:artifact}
     * @param advisories the ids of the advisories that the new version is not affected by
     */
    public record Change(Path file, int line, String before, String after, String artifact, String from, String to, Level level,
                         List<String> advisories) {
    }

    public FixPlan {
        changes = List.copyOf(changes);
        manual = List.copyOf(manual);
    }
}
