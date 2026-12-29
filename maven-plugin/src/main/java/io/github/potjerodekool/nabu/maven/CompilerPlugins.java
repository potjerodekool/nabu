package io.github.potjerodekool.nabu.maven;

import io.github.potjerodekool.nabu.build.BuildException;
import io.github.potjerodekool.nabu.build.ExternalPlugins;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.logging.Log;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.resolution.DependencyResolutionException;
import org.eclipse.aether.util.artifact.JavaScopes;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The compiler plugins of the {@code compilerPlugins} configuration: resolved by Maven (so its mirrors, proxies and logins apply), checked for a
 * signature, and given to the compiler as its plugin path.
 */
final class CompilerPlugins {

    private final RepositorySystem repositorySystem;
    private final RepositorySystemSession session;
    private final List<RemoteRepository> repositories;
    private final Log log;

    CompilerPlugins(final RepositorySystem repositorySystem,
                    final RepositorySystemSession session,
                    final List<RemoteRepository> repositories,
                    final Log log) {
        this.repositorySystem = repositorySystem;
        this.session = session;
        this.repositories = repositories;
        this.log = log;
    }

    /**
     * A plugin of the configuration: coordinates, or an id of the marketplace ({@code artifactId} is then null and {@code name} is the id).
     */
    record Declaration(String name, String artifactId, String version) {

        static Declaration parse(final String text) throws MojoExecutionException {
            final var parts = text == null ? new String[0] : text.strip().split(":", -1);

            for (final var part : parts) {
                if (part.isBlank()) {
                    throw invalid(text);
                }
            }

            return switch (parts.length) {
                case 2 -> new Declaration(parts[0], null, parts[1]);
                case 3 -> new Declaration(parts[0], parts[1], parts[2]);
                default -> throw invalid(text);
            };
        }

        private static MojoExecutionException invalid(final String text) {
            return new MojoExecutionException(
                    "A compiler plugin is groupId:artifactId:version or id:version of the marketplace, not: " + text);
        }
    }

    /**
     * @return The files of the plugins and their libraries, every one of them checked.
     */
    List<String> resolve(final List<String> plugins,
                         final List<String> keys,
                         final File keyring,
                         final List<String> unverified,
                         final Path projectDirectory,
                         final boolean offline) throws MojoExecutionException {
        if (plugins == null || plugins.isEmpty()) {
            return List.of();
        }

        final var declarations = new ArrayList<Declaration>();

        for (final var plugin : plugins) {
            declarations.add(Declaration.parse(plugin));
        }

        try {
            final var external = new ExternalPlugins(
                    Path.of(System.getProperty("user.home"), ".nabu"),
                    projectDirectory,
                    System.getenv(),
                    keys == null ? List.of() : keys,
                    keyring == null ? null : keyring.toPath(),
                    unverified == null ? List.of() : unverified,
                    offline
            );
            final var files = resolve(external, declarations);
            external.notices().forEach(log::warn);
            return files;
        } catch (final BuildException e) {
            throw new MojoExecutionException(e.getMessage(), e);
        }
    }

    private List<String> resolve(final ExternalPlugins external,
                                 final List<Declaration> declarations) throws MojoExecutionException {
        final var files = new ArrayList<String>();
        final var roots = new ArrayList<Dependency>();
        final var allRepositories = new ArrayList<>(repositories);
        // The marketplace id of each root that came from the marketplace, by groupId:artifactId.
        final var marketplaceIds = new LinkedHashMap<String, String>();

        for (final var declaration : declarations) {
            String groupId = declaration.name();
            String artifactId = declaration.artifactId();

            if (artifactId == null) {
                final var located = external.locate(declaration.name(), declaration.version());

                if (located.groupId() == null) {
                    ExternalPlugins.checkId(declaration.name(), located.jars());
                    located.jars().forEach(jar -> files.add(jar.toAbsolutePath().toString()));
                    continue;
                }

                groupId = located.groupId();
                artifactId = located.artifactId();
                marketplaceIds.put(groupId + ":" + artifactId, declaration.name());

                // Through the session, so a mirror or proxy of settings.xml applies to this repository too.
                final var repository = new RemoteRepository.Builder(
                        "nabu-" + declaration.name(), "default", located.repositoryUrl()).build();
                allRepositories.addAll(repositorySystem.newResolutionRepositories(session, List.of(repository)));
            }

            roots.add(new Dependency(
                    new DefaultArtifact(groupId, artifactId, "jar", declaration.version()), JavaScopes.RUNTIME));
        }

        if (roots.isEmpty()) {
            return files;
        }

        final var request = new DependencyRequest();
        request.setCollectRequest(new CollectRequest(roots, List.of(), allRepositories));
        final List<ArtifactResult> results;

        try {
            results = repositorySystem.resolveDependencies(session, request).getArtifactResults();
        } catch (final DependencyResolutionException e) {
            throw new MojoExecutionException("The compiler plugins cannot be resolved: " + e.getMessage(), e);
        }

        final Map<String, Path> jarsByName = new LinkedHashMap<>();

        for (final var result : results) {
            final var artifact = result.getArtifact();
            final var file = artifact.getFile().toPath();

            external.verify(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion(), file,
                    signatureOf(artifact, allRepositories));
            files.add(file.toAbsolutePath().toString());
            jarsByName.put(artifact.getGroupId() + ":" + artifact.getArtifactId(), file);
        }

        for (final var entry : marketplaceIds.entrySet()) {
            ExternalPlugins.checkId(entry.getValue(), List.of(jarsByName.get(entry.getKey())));
        }

        return files;
    }

    /**
     * @return The .asc file of the artifact, or null if no repository has one.
     */
    private Path signatureOf(final Artifact artifact,
                             final List<RemoteRepository> from) {
        final var signature = new DefaultArtifact(
                artifact.getGroupId(),
                artifact.getArtifactId(),
                artifact.getClassifier(),
                artifact.getExtension() + ".asc",
                artifact.getVersion());

        try {
            return repositorySystem.resolveArtifact(session, new ArtifactRequest(signature, from, null))
                    .getArtifact().getFile().toPath();
        } catch (final ArtifactResolutionException e) {
            log.debug("No signature of " + artifact + ": " + e.getMessage());
            return null;
        }
    }
}
