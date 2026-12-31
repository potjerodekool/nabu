package io.github.potjerodekool.nabu.security.osv;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** What the vulnerability database holds and where it came from; it is shown with every scan. */
public record DatabaseState(List<Source> sources) {

    public DatabaseState {
        sources = List.copyOf(sources);
    }

    /**
     * One source.
     *
     * @param name          {@code osv}
     * @param url           where it was downloaded (or the path it was imported from)
     * @param fetchedAt     when
     * @param records       the number of advisories kept (those with a Maven package)
     * @param skipped       the number of records read and left out (no Maven package)
     * @param archiveSha256 the SHA-256 of the archive or file that was downloaded or imported, or ""
     * @param archiveBytes  its size, or -1
     */
    public record Source(String name, String url, Instant fetchedAt, int records, int skipped, String archiveSha256, long archiveBytes) {
    }

    public static DatabaseState empty() {
        return new DatabaseState(List.of());
    }

    public boolean isEmpty() {
        return sources.isEmpty();
    }

    /** The time of the oldest source (the database is as old as its oldest part), or null if there is none. */
    public Instant oldest() {
        return sources.stream().map(Source::fetchedAt).min(Instant::compareTo).orElse(null);
    }

    public long ageDays(final Instant now) {
        final var oldest = oldest();
        return oldest == null ? -1 : Math.max(0, Duration.between(oldest, now).toDays());
    }

    /** For the report: one entry per source, and the age. */
    public java.util.Map<String, String> describe(final Instant now) {
        final var map = new java.util.LinkedHashMap<String, String>();
        if (sources.isEmpty()) {
            map.put("vulnerability-data", "none: run nabu security update");
            return map;
        }
        for (final var s : sources) {
            final var kind = Ecosystem.ofSource(s.name()).aPackage();
            map.put("vulnerability-data." + s.name(), s.records() + " advisories with " + kind + " (" + s.skipped() + " other records left out), from "
                    + s.url() + ", fetched " + s.fetchedAt() + ", archive sha256 " + (s.archiveSha256().isEmpty() ? "unknown" : s.archiveSha256()));
        }
        map.put("vulnerability-data.age-days", Long.toString(ageDays(now)));
        return map;
    }
}
