package io.github.potjerodekool.nabu.security.tools;

import io.github.potjerodekool.nabu.security.osv.Fetcher;
import io.github.potjerodekool.nabu.security.supply.Signatures;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Installs a tool from a catalog, in the steps of the design: check the platform, resolve the version, download from an allowed source
 * ({@link Fetcher#allowed}), verify the hash (twice: the downloader and here, on the bytes that are used), unpack without trusting the
 * names in the archive, run the health check, and only then register it. Whatever goes wrong removes what was made, so that a half
 * install is never active. <b>Nothing in a definition is run</b> except the executable of the verified artifact, with the arguments of
 * the definition and no shell.
 */
public final class Installer {

    private static final long MAX_UNPACKED = 2L * 1024 * 1024 * 1024;

    private final ToolStore store;
    private final Fetcher fetcher;
    private final ToolRuntime runtime;
    private final String platform;

    public Installer(final ToolStore store, final Fetcher fetcher, final ToolRuntime runtime, final String platform) {
        this.store = store;
        this.fetcher = fetcher;
        this.runtime = runtime;
        this.platform = platform;
    }

    /** {@code windows-x86_64}, {@code linux-aarch64}, {@code macos-aarch64}, ... */
    public static String currentPlatform() {
        final var os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final var arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        final var name = os.contains("win") ? "windows" : os.contains("mac") ? "macos" : "linux";
        final var cpu = arch.equals("amd64") || arch.equals("x86_64") ? "x86_64" : arch.equals("arm64") || arch.equals("aarch64") ? "aarch64" : arch;
        return name + "-" + cpu;
    }

    /**
     * @param version        the version to install, or null for the highest one that has an artifact for this platform
     * @param acceptUnverified the SHA-256 of the artifact that the user accepts for a tool that is not verified (null: none); it must be
     *                       the hash in the catalog, so that consent is for these bytes and not for whatever the catalog says later
     */
    public ToolStore.Installed install(final ToolDefinition tool, final String version, final String acceptUnverified, final Instant now) {
        return install(tool, version, acceptUnverified, null, now);
    }

    /**
     * @param catalogKey the id of the key that signed the catalog (null if it is not signed): recorded with the tool, because its list of revocations governs it.
     *                   <b>A tool, version or artifact that a list of revoked tools names is not installed.</b>
     */
    public ToolStore.Installed install(final ToolDefinition tool, final String version, final String acceptUnverified, final String catalogKey, final Instant now) {
        final var chosen = version != null ? version : tool.versionsFor(platform).stream().findFirst().orElse(null);
        if (chosen == null) {
            throw new ToolException(tool.id() + " has no version for " + platform + " (it has: " + tool.versions().stream().map(ToolDefinition.Version::version).toList() + ")");
        }
        final var def = tool.version(chosen);
        if (def == null) {
            throw new ToolException(tool.id() + " has no version " + chosen + " (it has: " + tool.versions().stream().map(ToolDefinition.Version::version).toList() + ")");
        }
        final var artifact = def.forPlatform(platform);
        if (artifact == null) {
            throw new ToolException(tool.id() + " " + chosen + " is not made for " + platform);
        }
        final var bundle = def.bundle(platform);
        final var bundleSha = def.bundleSha256(platform);
        final var hashes = new java.util.ArrayList<String>();
        bundle.forEach(a -> hashes.add(a.sha256()));
        hashes.add(bundleSha);
        final var revoked = new Revocations(store.root()).find(tool.id(), chosen, tool.trust(), hashes);
        if (revoked != null) {
            throw new ToolException(Revocations.message(tool.id(), chosen, revoked).replace(" (nabu security tools uninstall " + tool.id() + ", or install a version that is not revoked)", "")
                    + "; not installed");
        }
        if (tool.trust() == Trust.UNVERIFIED && !bundleSha.equals(acceptUnverified)) {
            throw new ToolException(tool.id() + " is not verified" + (tool.declaredTrust() != Trust.UNVERIFIED ? " (the catalog says " + tool.declaredTrust().lower()
                    + ", but it is not signed by a trusted key)" : "") + ". To install it anyway, accept these exact bytes with --accept-unverified " + bundleSha);
        }
        for (final var part : bundle) {
            if (!Fetcher.allowed(URI.create(part.url()))) {
                throw new ToolException(tool.id() + ": " + part.url() + " is not an allowed source (https only)");
            }
        }
        final var target = store.directory(tool.id(), chosen, platform);
        final var downloads = store.root().resolve(".download");
        final var file = downloads.resolve(tool.id() + "-" + chosen + ".part-" + System.nanoTime());
        try {
            Files.createDirectories(downloads);
            if (Files.exists(target)) {
                ToolStore.deleteTree(target);
            }
            Files.createDirectories(target);
            // the main artifact first: a wheel is unpacked into a directory that it brings
            for (final var part : bundle) {
                final var reported = fetcher.fetch(URI.create(part.url()), file, part.sha256());
                final var actual = Signatures.sha256(file);
                if (!actual.equals(part.sha256()) || (reported != null && !reported.equals(part.sha256()))) {
                    throw new ToolException(tool.id() + " " + chosen + ": " + (bundle.size() == 1 ? "the download" : "the download of " + part.url()) + " has the hash " + actual + ", the catalog says " + part.sha256() + "; not installed");
                }
                if (part.size() >= 0 && Files.size(file) != part.size()) {
                    throw new ToolException(tool.id() + " " + chosen + ": " + (bundle.size() == 1 ? "the download" : "the download of " + part.url()) + " is " + Files.size(file) + " bytes, the catalog says " + part.size() + "; not installed");
                }
                unpack(file, part, target, bundle.get(0).sitePackages());
                Files.deleteIfExists(file);
            }
            final var executable = target.resolve(artifact.executable()).normalize();
            if (!executable.startsWith(target) || !Files.isRegularFile(executable)) {
                throw new ToolException(tool.id() + " " + chosen + ": the executable " + artifact.executable() + " is not in the artifact");
            }
            makeExecutable(executable);
            // the hash of the whole installation, taken before anything is run in it
            final var manifest = TreeHash.manifest(target);
            final boolean checked = healthCheck(tool, executable, target);
            final var installed = new ToolStore.Installed(tool.id(), chosen, platform, bundleSha, tool.trust(), now, artifact.executable(), checked,
                    tool.name(), tool.category(), tool.outputFile(), tool.network(), tool.offline(), tool.command(), tool.configArgs(), tool.okExitCodes(), tool.timeoutSeconds(), tool.env(),
                    io.github.potjerodekool.nabu.security.supply.Signatures.sha256(executable), tool.healthCheck(), tool.outputFormat(), catalogKey, TreeHash.hash(manifest), tool.fileTypes(), tool.data(), tool.noResolveArgs(), tool.incompleteOutput());
            final var manifestFile = store.manifestFile(tool.id(), chosen, platform);
            Files.createDirectories(manifestFile.getParent());
            Files.writeString(manifestFile, manifest, StandardCharsets.UTF_8);
            store.register(installed);
            return installed;
        } catch (final IOException | RuntimeException e) {
            if (Files.exists(target)) {
                ToolStore.deleteTree(target);
            }
            try {
                Files.deleteIfExists(store.manifestFile(tool.id(), chosen, platform));
            } catch (final IOException ignored) {
                // a manifest without a registry entry is never used
            }
            removeEmptyParents(target, store.root());
            if (e instanceof ToolException te) {
                throw te;
            }
            throw new ToolException(tool.id() + " " + chosen + " could not be installed: " + e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(file);
                Files.deleteIfExists(file.resolveSibling(file.getFileName() + ".part"));
            } catch (final IOException e) {
                // a leftover download is in .download and is overwritten by the next one
            }
        }
    }

    /** What a failed install leaves is nothing: also not the empty directories of the tool and the version that were made for it. */
    private static void removeEmptyParents(final Path target, final Path root) {
        var dir = target.getParent();
        while (dir != null && dir.startsWith(root) && !dir.equals(root)) {
            try (var list = Files.list(dir)) {
                if (list.findAny().isPresent()) {
                    return;
                }
                Files.delete(dir);
            } catch (final IOException e) {
                return;
            }
            dir = dir.getParent();
        }
    }

    /** @return true if the check ran and passed, false if it was not run (a tool that needs isolation is not started in a runtime without it) */
    private boolean healthCheck(final ToolDefinition tool, final Path executable, final Path installDirectory) {
        if (tool.trust().needsIsolation() && !runtime.isolates()) {
            return false;
        }
        final var result = runtime.run(new ToolRuntime.RunRequest(executable, tool.healthCheck(), tool.env(), 60, 65536, installDirectory, null, false));
        if (result.timedOut() || result.exitCode() != 0) {
            throw new ToolException(tool.id() + " does not start (" + (result.timedOut() ? "no answer in 60 seconds" : "exit code " + result.exitCode())
                    + ") with " + String.join(" ", tool.healthCheck()) + (result.stderr() == null || result.stderr().isBlank() ? "" : ": " + lastLines(result.stderr(), 6))
                    + "; not installed");
        }
        return true;
    }

    /** The last lines of what the tool wrote to standard error: the reason (a traceback ends with it). */
    private static String lastLines(final String text, final int count) {
        final var lines = text.strip().lines().toList();
        return String.join(" / ", lines.subList(Math.max(0, lines.size() - count), lines.size()));
    }

    private static void unpack(final Path file, final ToolDefinition.Artifact artifact, final Path target, final String mainSite) throws IOException {
        if (artifact.wheel()) {
            final var into = artifact.into().replace(Catalog.SITE, mainSite == null ? "" : mainSite);
            if (artifact.into().contains(Catalog.SITE) && mainSite == null) {
                throw new ToolException("a wheel goes into " + Catalog.SITE + " and the main artifact has no site-packages");
            }
            unwheel(file, target.resolve(into).normalize(), target);
            return;
        }
        if (artifact.kind().equals("add-on")) {
            final var path = URI.create(artifact.url()).getPath();
            final var name = path.substring(path.lastIndexOf('/') + 1);
            final var out = target.resolve(artifact.into()).resolve(name).normalize();
            if (name.isEmpty() || !out.startsWith(target) || Files.exists(out)) {
                throw new ToolException("the add-on " + name + " does not have a place of its own inside the install directory");
            }
            Files.createDirectories(out.getParent());
            Files.copy(file, out);
            return;
        }
        if (artifact.kind().equals("file")) {
            final var executable = target.resolve(artifact.executable()).normalize();
            if (!executable.startsWith(target)) {
                throw new ToolException("the executable " + artifact.executable() + " is outside the install directory");
            }
            Files.createDirectories(executable.getParent());
            Files.copy(file, executable, StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        if (artifact.kind().equals("tar.gz")) {
            untar(file, target, artifact.skipLinks());
            return;
        }
        long total = 0;
        try (var zip = new ZipInputStream(Files.newInputStream(file))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                final var out = target.resolve(entry.getName()).normalize();
                if (!out.startsWith(target)) {
                    throw new ToolException("the archive has an entry outside the install directory: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                    continue;
                }
                Files.createDirectories(out.getParent());
                try (var os = Files.newOutputStream(out)) {
                    final var buffer = new byte[16384];
                    int n;
                    while ((n = zip.read(buffer)) > 0) {
                        total += n;
                        if (total > MAX_UNPACKED) {
                            throw new ToolException("the archive is larger than " + MAX_UNPACKED + " bytes unpacked");
                        }
                        os.write(buffer, 0, n);
                    }
                }
            }
        }
    }

    /**
     * Unpacks a Python wheel (a zip) into {@code site}, which must be inside {@code install}. Nothing in it is run: a wheel has no install script, and what pip would do with
     * {@code *.data} is limited to {@code purelib} and {@code platlib} (which go to the root of {@code site}); scripts, headers and other data are left out. A file in a directory
     * called {@code bin} is made executable (a wheel can carry a program, like semgrep-core).
     */
    private static void unwheel(final Path file, final Path site, final Path install) throws IOException {
        if (!site.startsWith(install)) {
            throw new ToolException("the directory " + site + " for a wheel is outside the install directory");
        }
        long total = 0;
        try (var zip = new ZipInputStream(Files.newInputStream(file))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                var name = entry.getName();
                final int data = name.indexOf(".data/");
                if (data > 0 && !name.substring(0, data).contains("/")) {
                    final var rest = name.substring(data + ".data/".length());
                    if (rest.startsWith("purelib/")) {
                        name = rest.substring("purelib/".length());
                    } else if (rest.startsWith("platlib/")) {
                        name = rest.substring("platlib/".length());
                    } else {
                        continue;
                    }
                }
                final var out = site.resolve(name).normalize();
                if (!out.startsWith(site)) {
                    throw new ToolException("the wheel has an entry outside the install directory: " + entry.getName());
                }
                if (entry.isDirectory() || name.isEmpty()) {
                    Files.createDirectories(out);
                    continue;
                }
                Files.createDirectories(out.getParent());
                try (var os = Files.newOutputStream(out)) {
                    final var buffer = new byte[16384];
                    int n;
                    while ((n = zip.read(buffer)) > 0) {
                        total += n;
                        if (total > MAX_UNPACKED) {
                            throw new ToolException("the wheel is larger than " + MAX_UNPACKED + " bytes unpacked");
                        }
                        os.write(buffer, 0, n);
                    }
                }
                if (out.getParent().getFileName() != null && out.getParent().getFileName().toString().equals("bin")) {
                    makeExecutable(out);
                }
            }
        }
    }

    /**
     * Unpacks a {@code .tar.gz} (ustar, with GNU long names and pax headers skipped). Links and devices are refused, an entry outside the
     * install directory is an error, and the unpacked size is limited like that of a zip.
     */
    private static void untar(final Path file, final Path target, final boolean skipLinks) throws IOException {
        long total = 0;
        try (var in = new java.util.zip.GZIPInputStream(Files.newInputStream(file))) {
            final var header = new byte[512];
            String longName = null;
            while (in.readNBytes(header, 0, 512) == 512) {
                if (isZero(header)) {
                    break;
                }
                final var size = octal(header, 124, 12);
                final char type = header[156] == 0 ? '0' : (char) header[156];
                var name = text(header, 0, 100);
                final var prefix = text(header, 345, 155);
                if (!prefix.isEmpty() && text(header, 257, 5).equals("ustar")) {
                    name = prefix + "/" + name;
                }
                if (type == 'L') {
                    longName = new String(in.readNBytes((int) size), StandardCharsets.UTF_8).replace("\0", "");
                    skipPadding(in, size);
                    continue;
                }
                if (type == 'x' || type == 'g') {
                    in.readNBytes((int) size);
                    skipPadding(in, size);
                    continue;
                }
                if (longName != null) {
                    name = longName;
                    longName = null;
                }
                if (skipLinks && (type == '1' || type == '2')) {
                    continue;
                }
                if (type == '1' || type == '2' || type == '3' || type == '4' || type == '6') {
                    throw new ToolException("the archive has a link or a device (" + name + "), which is not unpacked");
                }
                final var out = target.resolve(name).normalize();
                if (!out.startsWith(target)) {
                    throw new ToolException("the archive has an entry outside the install directory: " + name);
                }
                if (type == '5') {
                    Files.createDirectories(out);
                    continue;
                }
                Files.createDirectories(out.getParent());
                total += size;
                if (total > MAX_UNPACKED) {
                    throw new ToolException("the archive is larger than " + MAX_UNPACKED + " bytes unpacked");
                }
                try (var os = Files.newOutputStream(out)) {
                    long left = size;
                    final var buffer = new byte[16384];
                    while (left > 0) {
                        final int n = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                        if (n < 0) {
                            throw new ToolException("the archive ends in the middle of " + name);
                        }
                        os.write(buffer, 0, n);
                        left -= n;
                    }
                }
                skipPadding(in, size);
            }
        }
    }

    private static void skipPadding(final java.io.InputStream in, final long size) throws IOException {
        final long padding = (512 - size % 512) % 512;
        in.readNBytes((int) padding);
    }

    private static boolean isZero(final byte[] block) {
        for (final var b : block) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String text(final byte[] block, final int from, final int length) {
        int end = from;
        while (end < from + length && block[end] != 0) {
            end++;
        }
        return new String(block, from, end - from, StandardCharsets.UTF_8);
    }

    private static long octal(final byte[] block, final int from, final int length) {
        final var text = text(block, from, length).strip();
        if (text.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(text, 8);
        } catch (final NumberFormatException e) {
            throw new ToolException("the archive has a size that cannot be read: " + text);
        }
    }

    private static void makeExecutable(final Path file) {
        try {
            Files.setPosixFilePermissions(file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                    PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE, PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE));
        } catch (final UnsupportedOperationException | IOException e) {
            // not a POSIX file system: the file can be run as it is
        }
    }
}
