package io.github.potjerodekool.nabu.security;

/** An analysis: one of Nabu's own, or an adapter to an external tool. The core knows this contract and no scanner. */
public interface AnalysisProvider {

    /** A stable id, for example {@code nabu.sbom} or {@code gitleaks}. */
    String id();

    AnalysisCapabilities capabilities();

    /**
     * Runs the analysis. It must not throw for a problem of its own (a missing tool, a failed run): it returns a result with {@link
     * AnalysisResult#incomplete()} filled in, so that the gate can treat it as {@link GateOutcome#INCOMPLETE}.
     */
    AnalysisResult analyze(AnalysisContext context);
}
