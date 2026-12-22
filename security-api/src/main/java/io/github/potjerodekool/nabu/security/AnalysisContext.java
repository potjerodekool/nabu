package io.github.potjerodekool.nabu.security;

import java.nio.file.Path;

/**
 * What an analysis is asked to do.
 *
 * @param projectRoot the directory of the project
 * @param phase       the phase that the result is for
 * @param offline     true if nothing may use the network
 */
public record AnalysisContext(Path projectRoot, GatePhase phase, boolean offline) {

    public AnalysisContext {
        if (projectRoot == null || phase == null) {
            throw new IllegalArgumentException("projectRoot and phase are required");
        }
    }
}
