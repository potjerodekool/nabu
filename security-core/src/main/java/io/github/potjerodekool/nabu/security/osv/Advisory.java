package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.Severity;

import java.util.List;

/**
 * An advisory as it is stored: normalized from the record of a source, with where it came from. Two sources can say different things
 * about the same vulnerability; both records are kept, each with its source.
 *
 * @param source       the source ({@code osv}), the same name as in the database state
 * @param id           the id in that source ({@code GHSA-...}, {@code CVE-...})
 * @param aliases      other ids of the same vulnerability
 * @param summary      one line
 * @param details      the longer text (may be empty)
 * @param severity     the severity, or null if the record has none that can be understood (then the match says UNKNOWN as a {@link
 *                     Severity#MEDIUM} and says why)
 * @param severityBasis where the severity comes from: {@code CVSS_V3 7.5}, {@code database_specific HIGH}, or null
 * @param modified     the time of the last change at the source (ISO 8601), or ""
 * @param affected     the affected packages (Maven only)
 * @param references   URLs
 * @param recordSha256 the SHA-256 of the record as it was received, so that the normalized record can be traced back to its origin
 */
public record Advisory(String source, String id, List<String> aliases, String summary, String details, Severity severity,
                       String severityBasis, String modified, List<Affected> affected, List<String> references, String recordSha256) {

    public Advisory {
        aliases = List.copyOf(aliases);
        affected = List.copyOf(affected);
        references = List.copyOf(references);
    }

    /**
     * One package of an advisory.
     *
     * @param name     {@code group:artifact}
     * @param versions the affected versions that the record lists one by one
     * @param ranges   the affected ranges
     */
    public record Affected(String name, List<String> versions, List<Range> ranges) {

        public Affected {
            versions = List.copyOf(versions);
            ranges = List.copyOf(ranges);
        }
    }

    /** A range: {@code type} is ECOSYSTEM or SEMVER (GIT ranges are not stored), and the events are in the order of the record. */
    public record Range(String type, List<Event> events) {

        public Range {
            events = List.copyOf(events);
        }
    }

    /** {@code kind} is introduced, fixed, last_affected or limit. */
    public record Event(String kind, String version) {
    }
}
