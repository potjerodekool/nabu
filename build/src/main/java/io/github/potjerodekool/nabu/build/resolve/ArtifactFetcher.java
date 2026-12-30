package io.github.potjerodekool.nabu.build.resolve;

import io.github.potjerodekool.tools.model.Repository;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Gets the files of a Maven repository into a local cache (the same layout, by default {@code ~/.nabu/repository}) and lists the
 * versions of an artifact.
 *
 * <p>A file is in the cache only when its checksum was right: it is downloaded to a temporary file, checked against the
 * {@code .sha256} or else the {@code .sha1} file of the repository, and then moved into place. A checksum that does not match is an
 * error, not a reason to try the next repository. Next to the file the cache keeps {@code <file>.sha256}, the hash of what was
 * stored, for the lock file. It also keeps the detached PGP signature ({@code <file>.asc}) when the repository has one, or {@code <file>.asc.none}
 * when it has not; the signature is not verified (see {@code fetchSignature}). In offline mode only the cache is used.
 */
public final class ArtifactFetcher {

    /**
     * @param offline              use the cache only
     * @param allowMissingChecksum accept a file of which the repository has no checksum (default: that is an error)
     */
    public record Options(boolean offline, boolean allowMissingChecksum) {
        public static Options defaults() {
            return new Options(false, false);
        }
    }

    /** A file in the cache: its SHA-256, and the name of the repository it came from ({@code cache} when it was there already). */
    public record Fetched(Path file, String sha256, String repository) {
    }

    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]+");

    private final Path cacheRoot;
    private final Transport transport;
    private final Options options;
    /** One lock per file of the cache: two threads that want the same artifact download it once. */
    private final java.util.concurrent.ConcurrentHashMap<Path, Object> locks = new java.util.concurrent.ConcurrentHashMap<>();
    /** The repository that this fetcher downloaded a file from: the answer for it stays that one, whichever thread asks first. */
    private final java.util.concurrent.ConcurrentHashMap<Path, String> origins = new java.util.concurrent.ConcurrentHashMap<>();

    public ArtifactFetcher(final Path cacheRoot, final Transport transport, final Options options) {
        this.cacheRoot = cacheRoot.toAbsolutePath().normalize();
        this.transport = transport;
        this.options = options;
    }

    /** The cache of the user: {@code ~/.nabu/repository}. */
    public static Path defaultCache() {
        return Path.of(System.getProperty("user.home"), ".nabu", "repository");
    }

    public Path cacheRoot() {
        return cacheRoot;
    }

    // Artifacts

    public Fetched fetch(final MavenCoordinates coordinates, final List<Repository> repositories) {
        final Path target = cacheRoot.resolve(coordinates.path()).normalize();
        if (!target.startsWith(cacheRoot)) {
            throw new ResolveException("the path of " + coordinates + " is outside the cache");
        }
        synchronized (locks.computeIfAbsent(target, k -> new Object())) {
            return fetchLocked(coordinates, repositories, target);
        }
    }

    private Fetched fetchLocked(final MavenCoordinates coordinates, final List<Repository> repositories, final Path target) {
        final Path sidecar = sidecar(target);
        try {
            if (Files.isRegularFile(target)) {
                final String sha256 = Files.isRegularFile(sidecar)
                        ? Files.readString(sidecar, StandardCharsets.US_ASCII).strip()
                        : writeSidecar(target, sidecar);
                return new Fetched(target, sha256, origins.getOrDefault(target, "cache"));
            }
        } catch (final IOException e) {
            throw new ResolveException("cannot read " + target + ": " + e.getMessage(), e);
        }
        if (options.offline()) {
            throw new ResolveException(coordinates + " is not in the local repository (" + cacheRoot + ") and the build is offline");
        }
        if (repositories.isEmpty()) {
            throw new ResolveException("cannot get " + coordinates + ": no repository is configured (add a [repositories] table to project.toml, for example central = \"https://repo1.maven.org/maven2\")");
        }

        final List<String> notes = new ArrayList<>();
        for (final Repository repository : repositories) {
            final URI uri = uriOf(repository, coordinates.path());
            Path part = null;
            try {
                Files.createDirectories(target.getParent());
                part = Files.createTempFile(target.getParent(), ".part-", ".tmp");
                if (!transport.download(uri, part, repository)) {
                    notes.add(repository.name() + ": not found (" + uri + ")");
                    continue;
                }
                final String sha256 = verify(part, coordinates.path(), repository, uri);
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                part = null;
                Files.writeString(sidecar, sha256, StandardCharsets.US_ASCII);
                origins.put(target, repository.name());
                fetchSignature(repository, coordinates.path(), target);
                return new Fetched(target, sha256, repository.name());
            } catch (final IOException e) {
                notes.add(repository.name() + ": " + e.getMessage());
            } finally {
                deleteQuietly(part);
            }
        }
        throw new ResolveException("cannot get " + coordinates + ":\n  " + String.join("\n  ", notes));
    }

    /** The most that a detached signature may be: a real one is a few hundred bytes. */
    static final long MAX_SIGNATURE_BYTES = 64 * 1024;
    /** Both armor headers are found in Maven Central for a detached signature: {@code PGP SIGNATURE}, and {@code PGP MESSAGE} (picocli, MapStruct, Jandex). */
    private static final List<String> SIGNATURE_STARTS = List.of("-----BEGIN PGP SIGNATURE-----", "-----BEGIN PGP MESSAGE-----");

    /**
     * Keeps the detached signature that the repository publishes next to a file, as {@code <file>.asc} in the cache, or says that there is none:
     * an empty {@code <file>.asc.none}. <b>Nothing is verified here</b> (that needs a key that is trusted for the artifact, see
     * {@code docs/pgp-verification-proposal.md}); the point is to learn how much of what a build uses is signed at all. It never fails the
     * download: a signature that cannot be had (an error of the network, a file that is not a signature, a file that is too big) is
     * "none" or, when nothing could be said, nothing written ("not looked at").
     */
    private void fetchSignature(final Repository repository, final String path, final Path target) {
        final Path signature = signatureOf(target);
        final Path none = signature.resolveSibling(signature.getFileName() + ".none");
        Path part = null;
        try {
            part = Files.createTempFile(target.getParent(), ".part-", ".tmp");
            if (!transport.download(uriOf(repository, path + ".asc"), part, repository)) {
                Files.write(none, new byte[0]);
                return;
            }
            if (Files.size(part) > MAX_SIGNATURE_BYTES || !isArmored(Files.readString(part, StandardCharsets.ISO_8859_1))) {
                Files.write(none, new byte[0]);
                return;
            }
            Files.deleteIfExists(none);
            Files.move(part, signature, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            part = null;
        } catch (final IOException | RuntimeException e) {
            // not looked at: the file itself is fine
        } finally {
            deleteQuietly(part);
        }
    }

    private static boolean isArmored(final String text) {
        final String start = text.stripLeading();
        return SIGNATURE_STARTS.stream().anyMatch(start::startsWith);
    }

    private static Path signatureOf(final Path file) {
        return file.resolveSibling(file.getFileName() + ".asc");
    }

    /** Checks the downloaded file against the checksum of the repository; returns its SHA-256. */
    private String verify(final Path file, final String path, final Repository repository, final URI uri) throws IOException {
        final String sha256 = hash(file, "SHA-256");
        for (final String algorithm : List.of("SHA-256", "SHA-1")) {
            final String extension = algorithm.equals("SHA-256") ? ".sha256" : ".sha1";
            final String expected = readChecksum(repository, path + extension);
            if (expected == null) {
                continue;
            }
            final String actual = algorithm.equals("SHA-256") ? sha256 : hash(file, algorithm);
            if (!actual.equalsIgnoreCase(expected)) {
                throw new ResolveException(path + " from " + repository.name() + " (" + uri + ") does not match its " + extension
                        + " checksum: expected " + expected + ", got " + actual + ". Nothing was stored.");
            }
            return sha256;
        }
        if (!options.allowMissingChecksum()) {
            throw new ResolveException(path + " from " + repository.name() + " has no .sha256 or .sha1 checksum file, so it cannot be verified");
        }
        return sha256;
    }

    /** The hexadecimal checksum in the file at {@code path} of the repository, or null when there is none. */
    private String readChecksum(final Repository repository, final String path) throws IOException {
        final Path temp = Files.createTempFile("nabu-checksum-", ".tmp");
        try {
            if (!transport.download(uriOf(repository, path), temp, repository)) {
                return null;
            }
            final String text = Files.readString(temp, StandardCharsets.US_ASCII).strip();
            final String token = text.isEmpty() ? "" : text.split("\\s+")[0];
            if (!HEX.matcher(token).matches()) {
                throw new ResolveException("the checksum file " + path + " of " + repository.name() + " does not hold a checksum");
            }
            return token;
        } finally {
            deleteQuietly(temp);
        }
    }

    // Versions

    /**
     * The versions of an artifact that the repositories list in their {@code maven-metadata.xml}, all repositories together. The
     * list of a repository is kept in the cache ({@code maven-metadata-<repository>.xml}) and is used when the repository cannot be
     * reached or the build is offline.
     */
    public List<Version> versions(final String groupId, final String artifactId, final List<Repository> repositories) {
        final String directory = MavenCoordinates.groupDirectory(groupId, artifactId);
        final var all = new TreeSet<Version>();
        final List<String> notes = new ArrayList<>();
        boolean found = false;

        for (final Repository repository : repositories) {
            final Path cached = cacheRoot.resolve(directory).resolve("maven-metadata-" + segment(repository.name()) + ".xml").normalize();
            if (!options.offline()) {
                try {
                    Files.createDirectories(cached.getParent());
                    final Path part = Files.createTempFile(cached.getParent(), ".part-", ".tmp");
                    try {
                        if (transport.download(uriOf(repository, directory + "/maven-metadata.xml"), part, repository)) {
                            parseVersions(part); // refuse something that is not metadata before it replaces the copy in the cache
                            Files.move(part, cached, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                        } else {
                            notes.add(repository.name() + ": no maven-metadata.xml for " + groupId + ":" + artifactId);
                        }
                    } finally {
                        deleteQuietly(part);
                    }
                } catch (final IOException e) {
                    notes.add(repository.name() + ": " + e.getMessage());
                }
            }
            if (Files.isRegularFile(cached)) {
                try {
                    all.addAll(parseVersions(cached));
                    found = true;
                } catch (final IOException e) {
                    notes.add(repository.name() + ": " + e.getMessage());
                }
            }
        }
        if (!found) {
            throw new ResolveException("no versions of " + groupId + ":" + artifactId + " are known"
                    + (options.offline() ? " (offline: only the local repository was used)" : "")
                    + (notes.isEmpty() ? "" : ":\n  " + String.join("\n  ", notes)));
        }
        return List.copyOf(all);
    }

    static List<Version> parseVersions(final Path metadata) throws IOException {
        try (InputStream in = Files.newInputStream(metadata)) {
            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            final Document document = factory.newDocumentBuilder().parse(in);
            final var result = new ArrayList<Version>();
            final NodeList lists = document.getElementsByTagName("versions");
            for (int i = 0; i < lists.getLength(); i++) {
                final NodeList versions = ((Element) lists.item(i)).getElementsByTagName("version");
                for (int j = 0; j < versions.getLength(); j++) {
                    try {
                        result.add(Version.parse(versions.item(j).getTextContent()));
                    } catch (final IllegalArgumentException e) {
                        // a version that is not one is not a candidate
                    }
                }
            }
            return result;
        } catch (final IOException e) {
            throw e;
        } catch (final Exception e) {
            throw new IOException(metadata.getFileName() + " is not valid maven-metadata.xml: " + e.getMessage(), e);
        }
    }

    // Helpers

    private static Path sidecar(final Path file) {
        return file.resolveSibling(file.getFileName() + ".sha256");
    }

    private static String writeSidecar(final Path file, final Path sidecar) throws IOException {
        final String sha256 = hash(file, "SHA-256");
        Files.writeString(sidecar, sha256, StandardCharsets.US_ASCII);
        return sha256;
    }

    private static URI uriOf(final Repository repository, final String path) {
        final String url = repository.url().endsWith("/") ? repository.url() : repository.url() + "/";
        final URI base = URI.create(url);
        if ("http".equalsIgnoreCase(base.getScheme()) && !isLoopback(base.getHost())) {
            throw new ResolveException("repository " + repository.name() + " uses http (" + url + "): use https");
        }
        return base.resolve(path);
    }

    private static boolean isLoopback(final String host) {
        if (host == null) {
            return false;
        }
        final String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.equals("[::1]") || h.startsWith("127.");
    }

    private static String segment(final String name) {
        if (!name.matches("[A-Za-z0-9_\\-]+(\\.[A-Za-z0-9_\\-]+)*")) {
            throw new ResolveException("not a valid name for a repository: \"" + name + "\"");
        }
        return name;
    }

    static String hash(final Path file, final String algorithm) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            final MessageDigest digest = MessageDigest.getInstance(algorithm);
            final byte[] buffer = new byte[64 * 1024];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteQuietly(final Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (final IOException e) {
                // a leftover temporary file
            }
        }
    }
}
