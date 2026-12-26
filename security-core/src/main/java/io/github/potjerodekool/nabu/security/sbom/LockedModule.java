package io.github.potjerodekool.nabu.security.sbom;

import java.util.List;

/**
 * One module of {@code nabu.lock}. The name is that of the module, or {@code <module>:processors} {@code <module>:antlr} or
 * {@code <module>:junit-console} for what is resolved on its own for the annotation processors, the code generator and the test runner.
 */
public record LockedModule(String name, String declared, List<LockedArtifact> artifacts) {

    public LockedModule {
        artifacts = List.copyOf(artifacts);
    }
}
