package io.github.potjerodekool.nabu.security.osv;

import io.github.potjerodekool.nabu.security.Severity;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The vulnerability database on disk: a directory with {@code state.json} (the sources, when they were fetched, with the checksum of the
 * archive) and {@code advisories-<source>.jsonl}, one normalized advisory per line. A source is replaced as a whole when it is updated
 * (the OSV archive is a full snapshot), and the state is written last, so that a failed update leaves the database as it was.
 *
 * <p>The issue asked for SQLite. That needs a native library for every platform that Nabu runs on, and the data is read as a whole and
 * indexed in memory for a scan; so a plain file is used. The format is private to this class: a database can be replaced later without
 * changing what reads it.
 */
public final class OsvStore {

    public static final String SOURCE = "osv";
    private static final int FORMAT = 1;

    private final Path directory;
    private final Ecosystem ecosystem;
    /** The source that {@link #importOsv} replaces. */
    private final String source;

    public OsvStore(final Path directory) {
        this(directory, Ecosystem.MAVEN);
    }

    /**
     * The data of one ecosystem. That of Maven is in the directory itself; another one has a directory of its own in it, so that a build,
     * which needs Maven only, neither reads it nor counts its age.
     */
    public OsvStore(final Path directory, final Ecosystem ecosystem) {
        this.directory = ecosystem == Ecosystem.MAVEN ? directory : directory.resolve(ecosystem.id());
        this.ecosystem = ecosystem;
        this.source = ecosystem.source();
    }

    private OsvStore(final OsvStore other, final String source) {
        this.directory = other.directory;
        this.ecosystem = other.ecosystem;
        this.source = source;
    }

    /**
     * The store of an extra source of advisories in the OSV format (a vendor, or the organization itself), kept next to the data of OSV: an
     * import replaces only that source, and every source is matched.
     */
    public OsvStore extra(final String name) {
        if (!name.matches("[a-z0-9][a-z0-9._-]{0,39}")) {
            throw new IllegalStateException("the name of a source is 1 to 40 of a-z, 0-9, '.', '_' and '-', not " + name);
        }
        return new OsvStore(this, ecosystem.source() + "+" + name);
    }

    /** Takes an extra source out again; @return false if there is none of that name. */
    public boolean remove() {
        final var state = state();
        final var kept = state.sources().stream().filter(s -> !s.name().equals(source)).toList();
        if (kept.size() == state.sources().size()) {
            return false;
        }
        try {
            writeState(new DatabaseState(kept));
            Files.deleteIfExists(directory.resolve("advisories-" + source + ".jsonl"));
        } catch (final IOException e) {
            throw new IllegalStateException("cannot remove " + source + ": " + e.getMessage(), e);
        }
        return true;
    }

    public Path directory() {
        return directory;
    }

    /**
     * Imports the OSV records of Maven from a zip (as {@code all.zip} of the OSV bucket), a directory of {@code .json} files or one
     * {@code .json} file, as source {@code osv}.
     *
     * @param origin        what to show as the origin ({@code https://...} or the path)
     * @param archiveSha256 the checksum of {@code input}, or "" if there is none
     */
    public DatabaseState importOsv(final Path input, final String origin, final String archiveSha256, final Instant now) {
        final int[] imported = {0};
        final int[] skipped = {0};
        try {
            Files.createDirectories(directory);
            final var data = directory.resolve("advisories-" + source + ".jsonl");
            final var temporary = directory.resolve("advisories-" + source + ".jsonl.tmp");
            // one record at a time: the archive of npm does not fit in memory as objects
            try (BufferedWriter writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                if (Files.isDirectory(input)) {
                    try (var files = Files.walk(input)) {
                        for (final var file : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                            accept(Files.readString(file, StandardCharsets.UTF_8), file.toString(), writer, imported, skipped);
                        }
                    }
                } else if (input.getFileName().toString().endsWith(".zip")) {
                    try (var zip = new ZipInputStream(Files.newInputStream(input))) {
                        ZipEntry entry;
                        while ((entry = zip.getNextEntry()) != null) {
                            if (!entry.isDirectory() && entry.getName().endsWith(".json")) {
                                accept(new String(readLimited(zip, entry.getName()), StandardCharsets.UTF_8), entry.getName(), writer, imported, skipped);
                            }
                        }
                    }
                } else {
                    accept(Files.readString(input, StandardCharsets.UTF_8), input.toString(), writer, imported, skipped);
                }
            }
            // the data of OSV is never empty; an extra source without anything of this ecosystem is a wrong file or a wrong --ecosystem
            if (imported[0] == 0 && !source.equals(ecosystem.source())) {
                Files.delete(temporary);
                throw new IllegalStateException("there is no advisory with a package of " + ecosystem.id() + " in " + origin + ": nothing was changed");
            }
            final long size = Files.isDirectory(input) ? -1 : Files.size(input);
            Files.move(temporary, data, StandardCopyOption.REPLACE_EXISTING);
            final var kept = new ArrayList<DatabaseState.Source>(state().sources().stream().filter(s -> !s.name().equals(source)).toList());
            kept.add(new DatabaseState.Source(source, origin, now, imported[0], skipped[0], archiveSha256, size));
            final var state = new DatabaseState(kept);
            writeState(state);
            return state;
        } catch (final IOException e) {
            throw new IllegalStateException("cannot import " + input + ": " + e.getMessage(), e);
        }
    }

    private static final long MAX_RECORD = 16L * 1024 * 1024;

    private static byte[] readLimited(final InputStream in, final String name) throws IOException {
        final var out = new java.io.ByteArrayOutputStream();
        final var buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) > 0) {
            out.write(buffer, 0, n);
            if (out.size() > MAX_RECORD) {
                throw new IOException(name + " is larger than " + MAX_RECORD + " bytes: not an OSV record");
            }
        }
        return out.toByteArray();
    }

    private void accept(final String json, final String where, final BufferedWriter writer, final int[] imported, final int[] skipped)
            throws IOException {
        final Advisory advisory;
        try {
            advisory = OsvParser.parse(source, ecosystem, json);
        } catch (final IllegalArgumentException e) {
            throw new IllegalStateException(where + ": " + e.getMessage(), e);
        }
        if (advisory == null) {
            skipped[0]++;
            return;
        }
        // a raw line break is only ever structure in the output of Json (inside a string it is written as \n)
        writer.write(Json.write(toJson(advisory)).replaceAll("\\n\\s*", ""));
        writer.newLine();
        imported[0]++;
    }

    /** The state, or an empty one if there is no database. A state that cannot be read is an error, not an empty database. */
    public DatabaseState state() {
        final var file = directory.resolve("state.json");
        if (!Files.exists(file)) {
            return DatabaseState.empty();
        }
        try {
            final var root = JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
            if (!Long.valueOf(FORMAT).equals(root.get("format"))) {
                throw new IllegalStateException(file + ": unknown format (this nabu reads format " + FORMAT + "): run nabu security update");
            }
            final var sources = new ArrayList<DatabaseState.Source>();
            for (final var s : JsonReader.array(root.get("sources"))) {
                final var m = JsonReader.object(s);
                sources.add(new DatabaseState.Source((String) m.get("name"), (String) m.get("url"), Instant.parse((String) m.get("fetchedAt")),
                        ((Long) m.get("records")).intValue(), ((Long) m.get("skipped")).intValue(), (String) m.get("archiveSha256"),
                        (Long) m.get("archiveBytes")));
            }
            return new DatabaseState(sources);
        } catch (final IOException | RuntimeException e) {
            if (e instanceof IllegalStateException ise) {
                throw ise;
            }
            throw new IllegalStateException(file + " cannot be read (" + e.getMessage() + "): run nabu security update", e);
        }
    }

    private void writeState(final DatabaseState state) throws IOException {
        final var root = new LinkedHashMap<String, Object>();
        root.put("format", FORMAT);
        final var sources = new ArrayList<Object>();
        for (final var s : state.sources()) {
            final var m = new LinkedHashMap<String, Object>();
            m.put("name", s.name());
            m.put("url", s.url());
            m.put("fetchedAt", s.fetchedAt().toString());
            m.put("records", s.records());
            m.put("skipped", s.skipped());
            m.put("archiveSha256", s.archiveSha256());
            m.put("archiveBytes", s.archiveBytes());
            sources.add(m);
        }
        root.put("sources", sources);
        final var temporary = directory.resolve("state.json.tmp");
        Files.writeString(temporary, Json.write(root));
        Files.move(temporary, directory.resolve("state.json"), StandardCopyOption.REPLACE_EXISTING);
    }

    /** Reads the database; the state first, so that a database without a state is not used. */
    public Database load() {
        return load(name -> true);
    }

    /** As {@link #load()}, keeping only the advisories of a package that is wanted: the data of npm is large. */
    public Database load(final java.util.function.Predicate<String> wanted) {
        final var state = state();
        final var advisories = new ArrayList<Advisory>();
        for (final var source : state.sources()) {
            final var file = directory.resolve("advisories-" + source.name() + ".jsonl");
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isBlank()) {
                        final var advisory = fromJson(JsonReader.object(JsonReader.parse(line)));
                        if (advisory.affected().stream().anyMatch(a -> wanted.test(a.name()))) {
                            advisories.add(advisory);
                        }
                    }
                }
            } catch (final IOException | RuntimeException e) {
                throw new IllegalStateException(file + " cannot be read (" + e.getMessage() + "): run nabu security update", e);
            }
        }
        return new Database(state, advisories);
    }

    private static Map<String, Object> toJson(final Advisory a) {
        final var m = new LinkedHashMap<String, Object>();
        m.put("source", a.source());
        m.put("id", a.id());
        m.put("aliases", a.aliases());
        m.put("summary", a.summary());
        m.put("details", a.details());
        m.put("severity", a.severity() == null ? null : a.severity().name());
        m.put("severityBasis", a.severityBasis());
        m.put("modified", a.modified());
        m.put("references", a.references());
        m.put("recordSha256", a.recordSha256());
        final var affected = new ArrayList<Object>();
        for (final var p : a.affected()) {
            final var pm = new LinkedHashMap<String, Object>();
            pm.put("name", p.name());
            pm.put("versions", p.versions());
            final var ranges = new ArrayList<Object>();
            for (final var r : p.ranges()) {
                final var rm = new LinkedHashMap<String, Object>();
                rm.put("type", r.type());
                final var events = new ArrayList<Object>();
                for (final var e : r.events()) {
                    final var em = new LinkedHashMap<String, Object>();
                    em.put(e.kind(), e.version());
                    events.add(em);
                }
                rm.put("events", events);
                ranges.add(rm);
            }
            pm.put("ranges", ranges);
            affected.add(pm);
        }
        m.put("affected", affected);
        return m;
    }

    private static Advisory fromJson(final Map<String, Object> m) {
        final var affected = new ArrayList<Advisory.Affected>();
        for (final var p : JsonReader.array(m.get("affected"))) {
            final var pm = JsonReader.object(p);
            final var ranges = new ArrayList<Advisory.Range>();
            for (final var r : JsonReader.array(pm.get("ranges"))) {
                final var rm = JsonReader.object(r);
                final var events = new ArrayList<Advisory.Event>();
                for (final var e : JsonReader.array(rm.get("events"))) {
                    final var entry = JsonReader.object(e).entrySet().iterator().next();
                    events.add(new Advisory.Event(entry.getKey(), (String) entry.getValue()));
                }
                ranges.add(new Advisory.Range((String) rm.get("type"), events));
            }
            affected.add(new Advisory.Affected((String) pm.get("name"), strings(pm.get("versions")), ranges));
        }
        final var severity = (String) m.get("severity");
        return new Advisory((String) m.get("source"), (String) m.get("id"), strings(m.get("aliases")), (String) m.get("summary"),
                (String) m.get("details"), severity == null ? null : Severity.valueOf(severity), (String) m.get("severityBasis"),
                (String) m.get("modified"), affected, strings(m.get("references")), (String) m.get("recordSha256"));
    }

    private static List<String> strings(final Object o) {
        final var result = new ArrayList<String>();
        for (final var s : JsonReader.array(o)) {
            result.add((String) s);
        }
        return result;
    }
}
