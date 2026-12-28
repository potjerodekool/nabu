package io.github.potjerodekool.nabu.security;

import java.util.List;

/**
 * One finding, whatever tool or analysis made it. A tool's own format is translated to this record; the tool's original result stays in
 * {@link #originalResult()} for audit.
 *
 * @param id              identifies the finding in one report
 * @param ruleId          the rule of the tool or analysis
 * @param category        the kind of finding
 * @param severity        how serious
 * @param confidence      how sure the detection is
 * @param title           a short text
 * @param description     the longer text (may be empty)
 * @param location        where (may be null: a finding about a component has none)
 * @param componentId     the component (for example a package URL or {@code group:artifact:version}), or null
 * @param vulnerabilityId a CVE or advisory id, or null
 * @param sourceTool      the tool or analysis that found it
 * @param fingerprint     stable between scans; see {@link Fingerprints}
 * @param references      advisories, documentation, CVE links
 * @param status          what became of it
 * @param remediation     a possible fix or mitigation, or null
 * @param originalResult  the result of the tool as it came (text, JSON), or null
 */
public record SecurityFinding(String id,
                              String ruleId,
                              FindingCategory category,
                              Severity severity,
                              Confidence confidence,
                              String title,
                              String description,
                              Location location,
                              String componentId,
                              String vulnerabilityId,
                              String sourceTool,
                              String fingerprint,
                              List<String> references,
                              FindingStatus status,
                              String remediation,
                              String originalResult,
                              boolean exploited) {

    public SecurityFinding {
        require(id, "id");
        require(ruleId, "ruleId");
        require(category, "category");
        require(severity, "severity");
        require(confidence, "confidence");
        require(title, "title");
        require(sourceTool, "sourceTool");
        require(fingerprint, "fingerprint");
        require(status, "status");
        description = description == null ? "" : description;
        references = references == null ? List.of() : List.copyOf(references);
    }

    private static void require(final Object value, final String name) {
        if (value == null) {
            throw new IllegalArgumentException(name + " is required");
        }
    }

    /** A finding of which it is not said that the vulnerability is being exploited. */
    public SecurityFinding(final String id, final String ruleId, final FindingCategory category, final Severity severity,
                           final Confidence confidence, final String title, final String description, final Location location,
                           final String componentId, final String vulnerabilityId, final String sourceTool, final String fingerprint,
                           final List<String> references, final FindingStatus status, final String remediation, final String originalResult) {
        this(id, ruleId, category, severity, confidence, title, description, location, componentId, vulnerabilityId, sourceTool, fingerprint,
                references, status, remediation, originalResult, false);
    }

    /** The same finding, of which the vulnerability is known to be exploited. The fingerprint is the same: an exception stays valid. */
    public SecurityFinding asExploited() {
        return new SecurityFinding(id, ruleId, category, severity, confidence, title, description, location, componentId,
                vulnerabilityId, sourceTool, fingerprint, references, status, remediation, originalResult, true);
    }

    /** A finding with the fingerprint computed from its parts, {@link FindingStatus#OPEN} and no remediation or original result. */
    public static SecurityFinding of(final String id,
                                     final String ruleId,
                                     final FindingCategory category,
                                     final Severity severity,
                                     final Confidence confidence,
                                     final String title,
                                     final String description,
                                     final Location location,
                                     final String componentId,
                                     final String vulnerabilityId,
                                     final String sourceTool,
                                     final List<String> references) {
        return new SecurityFinding(id, ruleId, category, severity, confidence, title, description, location, componentId,
                vulnerabilityId, sourceTool,
                Fingerprints.of(category, ruleId, sourceTool, vulnerabilityId, componentId, location),
                references, FindingStatus.OPEN, null, null);
    }

    /** The same finding with another status. */
    public SecurityFinding withStatus(final FindingStatus newStatus) {
        return new SecurityFinding(id, ruleId, category, severity, confidence, title, description, location, componentId,
                vulnerabilityId, sourceTool, fingerprint, references, newStatus, remediation, originalResult, exploited);
    }
}
