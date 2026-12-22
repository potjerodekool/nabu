package io.github.potjerodekool.nabu.security;

import java.util.Set;

/**
 * What an analysis can do and needs.
 *
 * @param languages     the languages it understands (empty: it does not depend on a language)
 * @param fileTypes     the file types it looks at, such as {@code jar} or {@code toml} (empty: any)
 * @param phases        the phases in which it can run
 * @param requiredTools the external tools it needs (empty: none)
 * @param platforms     the platforms it runs on, such as {@code linux-x86_64} (empty: all)
 * @param offline       true if it works without a network
 */
public record AnalysisCapabilities(Set<String> languages,
                                   Set<String> fileTypes,
                                   Set<GatePhase> phases,
                                   Set<String> requiredTools,
                                   Set<String> platforms,
                                   boolean offline) {

    public AnalysisCapabilities {
        languages = languages == null ? Set.of() : Set.copyOf(languages);
        fileTypes = fileTypes == null ? Set.of() : Set.copyOf(fileTypes);
        phases = phases == null ? Set.of() : Set.copyOf(phases);
        requiredTools = requiredTools == null ? Set.of() : Set.copyOf(requiredTools);
        platforms = platforms == null ? Set.of() : Set.copyOf(platforms);
    }
}
