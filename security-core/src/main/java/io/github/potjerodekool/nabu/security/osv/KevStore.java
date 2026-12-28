package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The Known Exploited Vulnerabilities catalog of CISA, kept next to the advisories: the file as it was received, and where it came from. A CVE that
 * is in it is being exploited; <b>one that is not in it may be too</b>.
 */
public final class KevStore {

    public static final String DEFAULT_URL = "https://www.cisa.gov/sites/default/files/feeds/known_exploited_vulnerabilities.json";

    private static final Pattern CVE = Pattern.compile("CVE-\\d{4}-\\d{4,}");
    private static final long MAX_SIZE = 64L * 1024 * 1024;

    /**
     * @param cves      the CVE ids of the catalog
     * @param url       where it was downloaded, or the path it was imported from
     * @param fetchedAt when
     * @param sha256    the checksum of the file
     */
    public record Catalog(Set<String> cves, String url, Instant fetchedAt, String sha256) {

        public Catalog {
            cves = Set.copyOf(cves);
        }

        public long ageDays(final Instant now) {
            return Math.max(0, Duration.between(fetchedAt, now).toDays());
        }

        /** The finding, marked if its vulnerability id is in the catalog. */
        public SecurityFinding mark(final SecurityFinding finding) {
            return finding.vulnerabilityId() != null && cves.contains(finding.vulnerabilityId()) ? finding.asExploited() : finding;
        }

        public boolean contains(final Advisory advisory) {
            return cves.contains(advisory.id()) || advisory.aliases().stream().anyMatch(cves::contains);
        }

        /** For the report. */
        public Map<String, String> describe(final Instant now) {
            final var map = new LinkedHashMap<String, String>();
            map.put("exploited-catalog", cves.size() + " CVEs, from " + url + ", fetched " + fetchedAt + ", sha256 " + sha256);
            map.put("exploited-catalog.age-days", Long.toString(ageDays(now)));
            return map;
        }
    }

    private final Path directory;

    public KevStore(final Path directory) {
        this.directory = directory;
    }

    /** Checks the file and keeps it. */
    public Catalog importCatalog(final Path input, final String origin, final Instant now) {
        try {
            final var cves = cves(input);
            final var sha = Fetcher.HttpFetcher.sha256(input);
            Files.createDirectories(directory);
            final var temporary = directory.resolve("kev.json.tmp");
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, directory.resolve("kev.json"), StandardCopyOption.REPLACE_EXISTING);
            final var state = new LinkedHashMap<String, Object>();
            state.put("url", origin);
            state.put("fetchedAt", now.toString());
            state.put("sha256", sha);
            Files.writeString(directory.resolve("kev-state.json"), Json.write(state));
            return new Catalog(cves, origin, now, sha);
        } catch (final IOException e) {
            throw new IllegalStateException("cannot import " + input + ": " + e.getMessage(), e);
        }
    }

    /** The catalog, or null if there is none. One that cannot be read, or is not the file that was imported, is an error. */
    public Catalog load() {
        final var stateFile = directory.resolve("kev-state.json");
        if (!Files.exists(stateFile)) {
            return null;
        }
        final var file = directory.resolve("kev.json");
        try {
            final var state = JsonReader.object(JsonReader.parse(Files.readString(stateFile, StandardCharsets.UTF_8)));
            final var sha = (String) state.get("sha256");
            if (!Fetcher.HttpFetcher.sha256(file).equals(sha)) {
                throw new IllegalStateException(file + " is not the file that was imported: run nabu security update --kev");
            }
            return new Catalog(cves(file), (String) state.get("url"), Instant.parse((String) state.get("fetchedAt")), sha);
        } catch (final IOException | RuntimeException e) {
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException(stateFile + " cannot be read (" + e.getMessage() + "): run nabu security update --kev", e);
        }
    }

    private static Set<String> cves(final Path file) throws IOException {
        if (Files.size(file) > MAX_SIZE) {
            throw new IllegalStateException(file + " is larger than " + MAX_SIZE + " bytes: not the catalog of exploited vulnerabilities");
        }
        final var result = new HashSet<String>();
        try {
            final var root = JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
            for (final var entry : JsonReader.array(root.get("vulnerabilities"))) {
                final var id = JsonReader.object(entry).get("cveID");
                if (!(id instanceof String s) || !CVE.matcher(s).matches()) {
                    throw new IllegalStateException(file + ": an entry without a CVE id: not the catalog of exploited vulnerabilities");
                }
                result.add(s);
            }
        } catch (final RuntimeException e) {
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException(file + " is not the catalog of exploited vulnerabilities: " + e.getMessage(), e);
        }
        if (result.isEmpty()) {
            throw new IllegalStateException(file + " lists no vulnerability: not the catalog of exploited vulnerabilities");
        }
        return result;
    }
}
