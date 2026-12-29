package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.osv.JsonReader;
import io.github.potjerodekool.nabu.security.report.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The lists of revoked tools that signed catalogs carried, as the last ones that were seen ({@code revocations.json} in the store of the tools): a tool is checked against
 * them when it is installed and when it is started, also offline. <b>A list counts only from a signed catalog</b> (a catalog that is not signed has no say), a list that is older
 * than the one that is known is not taken (no going back to what was revoked less), and <b>a list of a publisher of the keyring cannot revoke an official tool</b>. A tool of a
 * community catalog needs a list that is not older than the limit of the policy ({@code tools.revocation-max-age-days}), or a mandatory check that uses it is INCOMPLETE.
 */
public final class Revocations {

    /** One list: the entries of one signing key and when it was issued. {@code ceiling} is what that key may do: OFFICIAL lists may revoke any tool. */
    public record Listing(String keyId, Trust ceiling, Instant issued, Instant recordedAt, List<Catalog.Revocation> entries) {
    }

    private final Path file;

    public Revocations(final Path storeRoot) {
        this.file = storeRoot.resolve("revocations.json");
    }

    public List<Listing> lists() {
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            final var map = JsonReader.object(JsonReader.parse(Files.readString(file, StandardCharsets.UTF_8)));
            if (!Long.valueOf(1).equals(map.get("format"))) {
                throw new ToolException(file + ": unknown format (this nabu reads format 1)");
            }
            final var result = new ArrayList<Listing>();
            for (final var item : JsonReader.array(map.get("lists"))) {
                final var m = JsonReader.object(item);
                final var entries = new ArrayList<Catalog.Revocation>();
                for (final var e : JsonReader.array(m.get("entries"))) {
                    final var em = JsonReader.object(e);
                    entries.add(new Catalog.Revocation((String) em.get("id"), (String) em.get("version"), (String) em.get("sha256"), (String) em.get("reason"),
                            LocalDate.parse((String) em.get("date"))));
                }
                result.add(new Listing((String) m.get("keyId"), Trust.parse((String) m.get("ceiling")), m.get("issued") == null ? null : Instant.parse((String) m.get("issued")),
                        Instant.parse((String) m.get("recordedAt")), entries));
            }
            return result;
        } catch (final IOException | RuntimeException e) {
            if (e instanceof ToolException te) {
                throw te;
            }
            throw new ToolException(file + " cannot be read (" + e.getMessage() + "): read a catalog again (nabu security tools catalog)");
        }
    }

    /**
     * Keeps the list of a signed catalog, in place of the one of the same key that was kept. A catalog that is not signed, and one that was issued before the list that is kept, change nothing.
     *
     * @return what happened, for the user, or null if nothing is to be said
     */
    public String record(final Catalog catalog, final Instant now) {
        if (catalog.ceiling() == Trust.UNVERIFIED) {
            return catalog.revocations().isEmpty() ? null : catalog.revocations().size() + " revocation" + (catalog.revocations().size() == 1 ? "" : "s")
                    + " in a catalog that is not signed by a trusted key are not used";
        }
        final var keyId = catalog.signature().keyId();
        final var all = new ArrayList<>(lists());
        final var old = all.stream().filter(l -> l.keyId().equals(keyId)).findFirst().orElse(null);
        if (old != null && old.issued() != null && (catalog.issued() == null || catalog.issued().isBefore(old.issued()))) {
            return "the list of revoked tools of this catalog (" + (catalog.issued() == null ? "no date" : catalog.issued()) + ") is older than the one that is kept ("
                    + old.issued() + "); the kept one stays";
        }
        all.removeIf(l -> l.keyId().equals(keyId));
        all.add(new Listing(keyId, catalog.ceiling(), catalog.issued(), now, catalog.revocations()));
        write(all);
        return null;
    }

    /**
     * The revocation that covers this tool, or null.
     *
     * @param toolTrust the trust of the tool: an official tool is revoked only by a list of an official key
     * @param hashes    the SHA-256 of the artifact and of the executable (either may be named by an entry)
     */
    public Catalog.Revocation find(final String id, final String version, final Trust toolTrust, final List<String> hashes) {
        for (final var list : lists()) {
            if (toolTrust == Trust.OFFICIAL && list.ceiling() != Trust.OFFICIAL) {
                continue;
            }
            for (final var e : list.entries()) {
                if (e.id().equals(id) && (e.version() == null || e.version().equals(version)) && (e.sha256() == null || hashes.contains(e.sha256()))) {
                    return e;
                }
            }
        }
        return null;
    }

    /** Why a tool that is installed may not be used because of a revocation, or null. */
    public String problem(final ToolStore.Installed tool) {
        final var hashes = new ArrayList<String>();
        hashes.add(tool.sha256());
        if (tool.executableSha256() != null) {
            hashes.add(tool.executableSha256());
        }
        final var e = find(tool.id(), tool.version(), tool.trust(), hashes);
        return e == null ? null : message(tool.id(), tool.version(), e);
    }

    public static String message(final String id, final String version, final Catalog.Revocation e) {
        return id + " " + version + " is revoked since " + e.date() + ": " + e.reason() + " (nabu security tools uninstall " + id + ", or install a version that is not revoked)";
    }

    /**
     * For a verified tool of a community catalog: whether the list of revoked tools of its catalog is known and not too old. An official tool needs none, and one that is not verified has no signed catalog (and is not run without isolation).
     *
     * @return null if it is fine
     */
    public String ageProblem(final ToolStore.Installed tool, final Instant now, final int maxDays) {
        if (tool.trust() != Trust.VERIFIED) {
            return null;   // an official tool needs no list; one that is not verified has no catalog that a list could come from, and is not run without isolation
        }
        if (tool.catalogKey() != null && tool.catalogKey().startsWith(SecurityPlugins.CATALOG_KEY)) {
            return null;   // from a plugin of the project: what is revoked is its key (the policy), there is no list of a catalog
        }
        if (tool.catalogKey() == null) {
            return tool.id() + " came from a catalog whose signature is not recorded, so its list of revoked tools is unknown (install it again)";
        }
        final var list = lists().stream().filter(l -> l.keyId().equals(tool.catalogKey())).findFirst().orElse(null);
        if (list == null) {
            return "no list of revoked tools is known of the catalog that " + tool.id() + " came from (key " + tool.catalogKey() + "; nabu security tools list --catalog <file> reads one)";
        }
        if (list.issued() == null) {
            return "the catalog that " + tool.id() + " came from does not say when it was issued, so its list of revoked tools may be old";
        }
        final var days = Duration.between(list.issued(), now).toDays();
        if (days > maxDays) {
            return "the list of revoked tools of the catalog that " + tool.id() + " came from is " + days + " days old (issued " + list.issued() + "), and tools.revocation-max-age-days is "
                    + maxDays + " (read the catalog again: nabu security tools list --catalog <file>)";
        }
        return null;
    }

    private void write(final List<Listing> all) {
        final var lists = new ArrayList<Object>();
        for (final var l : all) {
            final var m = new LinkedHashMap<String, Object>();
            m.put("keyId", l.keyId());
            m.put("ceiling", l.ceiling().lower());
            if (l.issued() != null) {
                m.put("issued", l.issued().toString());
            }
            m.put("recordedAt", l.recordedAt().toString());
            final var entries = new ArrayList<Object>();
            for (final var e : l.entries()) {
                final var em = new LinkedHashMap<String, Object>();
                em.put("id", e.id());
                if (e.version() != null) {
                    em.put("version", e.version());
                }
                if (e.sha256() != null) {
                    em.put("sha256", e.sha256());
                }
                em.put("reason", e.reason());
                em.put("date", e.date().toString());
                entries.add(em);
            }
            m.put("entries", entries);
            lists.add(m);
        }
        final Map<String, Object> root = new LinkedHashMap<>();
        root.put("format", 1);
        root.put("lists", lists);
        try {
            Files.createDirectories(file.getParent());
            final var temporary = file.resolveSibling("revocations.json.tmp");
            Files.writeString(temporary, Json.write(root), StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (final IOException e) {
            throw new ToolException("cannot write the list of revoked tools: " + e.getMessage());
        }
    }

    /** For tests and messages: the age of a list in whole days, or -1. */
    static long ageDays(final Listing list, final Instant now) {
        return list.issued() == null ? -1 : Duration.between(list.issued(), now).toDays();
    }
}
