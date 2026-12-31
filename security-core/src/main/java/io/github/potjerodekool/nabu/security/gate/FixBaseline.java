package io.github.potjerodekool.nabu.security.gate;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The vulnerabilities that {@code nabu security fix --apply} leaves where they are, by the fingerprint of their finding. The build that follows
 * the fix, in the same process, does not block on them: they were there before, and without this no change could be tested while another
 * vulnerability is left. Everything else blocks as always, also a vulnerability of a new version. It is only held in memory: no file, option or
 * variable of the system can set it, and the release gate does not read it.
 */
public final class FixBaseline {

    private static final Map<Path, Set<String>> BASELINES = new ConcurrentHashMap<>();

    private FixBaseline() {
    }

    public static void set(final Path projectDirectory, final Set<String> fingerprints) {
        BASELINES.put(key(projectDirectory), Set.copyOf(fingerprints));
    }

    public static Set<String> of(final Path projectDirectory) {
        return BASELINES.getOrDefault(key(projectDirectory), Set.of());
    }

    public static void clear(final Path projectDirectory) {
        BASELINES.remove(key(projectDirectory));
    }

    private static Path key(final Path projectDirectory) {
        return projectDirectory.toAbsolutePath().normalize();
    }
}
