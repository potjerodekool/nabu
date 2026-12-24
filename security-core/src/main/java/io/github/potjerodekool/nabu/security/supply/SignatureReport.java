package io.github.potjerodekool.nabu.security.supply;

import io.github.potjerodekool.nabu.security.sbom.LockReader;
import io.github.potjerodekool.nabu.security.sbom.LockedArtifact;
import io.github.potjerodekool.nabu.security.sbom.SbomException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which of the artifacts of {@code nabu.lock} came with a detached PGP signature ({@code .asc}) from their repository. The build keeps the
 * signature next to the file in the local repository ({@code <file>.asc}) or says that there is none ({@code <file>.asc.none}).
 * <b>Nothing is verified</b>: a signature that is there says only that the repository has one, not that it is right or that a key
 * is trusted (see {@code docs/pgp-verification-proposal.md}). The report is for learning how much is signed at all.
 */
public final class SignatureReport {

    /** What is known about one artifact. */
    public enum State {
        /** The repository has a signature file and the build kept it. */
        SIGNATURE,
        /** The repository has none. */
        NONE,
        /** Not looked at: the file was in the cache before the build looked for signatures, it was fetched offline, or the file is not in the repository at all. */
        UNKNOWN
    }

    /** One artifact of the lock (a package URL, once even when several modules use it) and what is known about it. */
    public record Entry(String purl, State state) {
    }

    private SignatureReport() {
    }

    public static List<Entry> of(final Path projectRoot, final Path repository) {
        final var lock = projectRoot.resolve("nabu.lock");
        if (!Files.isRegularFile(lock)) {
            return List.of();
        }
        final var repo = repository.toAbsolutePath().normalize();
        final Map<String, Entry> entries = new LinkedHashMap<>();
        try {
            for (final var module : LockReader.read(lock)) {
                for (final var a : module.artifacts()) {
                    entries.computeIfAbsent(a.purl(), purl -> new Entry(purl, stateOf(repo, a)));
                }
            }
        } catch (final SbomException e) {
            throw new SupplyException(e.getMessage());
        }
        return new ArrayList<>(entries.values());
    }

    private static State stateOf(final Path repo, final LockedArtifact a) {
        final var file = fileOf(repo, a);
        if (file == null) {
            return State.UNKNOWN;
        }
        final var name = file.getFileName().toString();
        if (Files.isRegularFile(file.resolveSibling(name + ".asc"))) {
            return State.SIGNATURE;
        }
        return Files.isRegularFile(file.resolveSibling(name + ".asc.none")) ? State.NONE : State.UNKNOWN;
    }

    /** The file of the artifact in the local repository, or null if it is not there, is a link, or its coordinates would leave the repository. */
    static Path fileOf(final Path repo, final LockedArtifact a) {
        if (a.groupId().contains("..") || a.artifactId().contains("..") || a.version().contains("..")) {
            return null;
        }
        final var name = a.artifactId() + "-" + a.version() + (a.classifier() == null ? "" : "-" + a.classifier()) + "." + a.extension();
        final var file = repo.resolve(a.groupId().replace('.', '/')).resolve(a.artifactId()).resolve(a.version()).resolve(name).normalize();
        return file.startsWith(repo) && Files.isRegularFile(file) && !Files.isSymbolicLink(file) ? file : null;
    }
}
