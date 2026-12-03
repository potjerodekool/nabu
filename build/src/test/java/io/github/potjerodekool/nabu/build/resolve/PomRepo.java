package io.github.potjerodekool.nabu.build.resolve;

import io.github.potjerodekool.tools.model.Repository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** A Maven repository on disk, for tests: poms and jars (with checksums) that a test describes in a line or two. */
final class PomRepo {

    private final Path root;

    PomRepo(final Path root) {
        this.root = root;
    }

    Repository repository() {
        return new Repository("test", root.toUri().toString());
    }

    /** {@code pom("g:a:1.0")} starts a pom; {@link Pom#publish()} writes it, and a jar unless the packaging is pom. */
    Pom pom(final String gav) {
        final String[] p = gav.split(":");
        return new Pom(p[0], p[1], p[2]);
    }

    /** Publishes a jar and a pom without dependencies. */
    PomRepo leaf(final String... gavs) {
        for (final String gav : gavs) {
            pom(gav).publish();
        }
        return this;
    }

    void metadata(final String groupId, final String artifactId, final String... versions) {
        final var sb = new StringBuilder("<metadata><versioning><versions>");
        for (final String v : versions) {
            sb.append("<version>").append(v).append("</version>");
        }
        write(groupId.replace('.', '/') + "/" + artifactId + "/maven-metadata.xml", sb.append("</versions></versioning></metadata>").toString());
    }

    void write(final String path, final String content) {
        try {
            final Path file = root.resolve(path);
            Files.createDirectories(file.getParent());
            final byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            Files.write(file, bytes);
            Files.writeString(root.resolve(path + ".sha256"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch (final IOException e) {
            throw new UncheckedIOException(e);
        } catch (final java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    final class Pom {
        private final String groupId;
        private final String artifactId;
        private final String version;
        private String parent = "";
        private String packaging = "";
        private final StringBuilder properties = new StringBuilder();
        private final StringBuilder management = new StringBuilder();
        private final StringBuilder dependencies = new StringBuilder();
        private final StringBuilder extra = new StringBuilder();
        private boolean omitGroup;

        Pom(final String groupId, final String artifactId, final String version) {
            this.groupId = groupId;
            this.artifactId = artifactId;
            this.version = version;
        }

        Pom parent(final String gav) {
            final String[] p = gav.split(":");
            parent = "<parent><groupId>" + p[0] + "</groupId><artifactId>" + p[1] + "</artifactId><version>" + p[2] + "</version></parent>";
            omitGroup = true;
            return this;
        }

        Pom packaging(final String packaging) {
            this.packaging = "<packaging>" + packaging + "</packaging>";
            return this;
        }

        Pom property(final String name, final String value) {
            properties.append('<').append(name).append('>').append(value).append("</").append(name).append('>');
            return this;
        }

        /** {@code dep("g:a:1.0")}, {@code dep("g:a:1.0:runtime")}, {@code dep("g:a")} (no version: managed). */
        Pom dep(final String gav, final String... more) {
            dependencies.append(dependency(gav, more));
            return this;
        }

        Pom manage(final String gav, final String... more) {
            management.append(dependency(gav, more));
            return this;
        }

        Pom bom(final String gav) {
            management.append(dependency(gav, "<type>pom</type>", "<scope>import</scope>"));
            return this;
        }

        Pom raw(final String xml) {
            extra.append(xml);
            return this;
        }

        private static String dependency(final String gav, final String... more) {
            final String[] p = gav.split(":");
            final var sb = new StringBuilder("<dependency><groupId>").append(p[0]).append("</groupId><artifactId>").append(p[1])
                    .append("</artifactId>");
            if (p.length > 2 && !p[2].isEmpty()) {
                sb.append("<version>").append(p[2]).append("</version>");
            }
            if (p.length > 3) {
                sb.append("<scope>").append(p[3]).append("</scope>");
            }
            for (final String m : more) {
                sb.append(m);
            }
            return sb.append("</dependency>").toString();
        }

        static String exclusion(final String groupId, final String artifactId) {
            return "<exclusions><exclusion><groupId>" + groupId + "</groupId><artifactId>" + artifactId + "</artifactId></exclusion></exclusions>";
        }

        PomRepo publish() {
            final String xml = "<project>" + parent
                    + (omitGroup ? "" : "<groupId>" + groupId + "</groupId>") + "<version>" + version + "</version>"
                    + "<artifactId>" + artifactId + "</artifactId>" + packaging
                    + (properties.length() > 0 ? "<properties>" + properties + "</properties>" : "")
                    + (management.length() > 0 ? "<dependencyManagement><dependencies>" + management + "</dependencies></dependencyManagement>" : "")
                    + (dependencies.length() > 0 ? "<dependencies>" + dependencies + "</dependencies>" : "")
                    + extra + "</project>";
            final String base = groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version;
            write(base + ".pom", xml);
            if (!packaging.contains("pom")) {
                write(base + ".jar", "jar of " + groupId + ":" + artifactId + ":" + version);
            }
            return PomRepo.this;
        }
    }

    static List<String> names(final DependencyResolver.Resolution resolution) {
        return resolution.artifacts().stream()
                .map(r -> r.coordinates().artifactId() + ":" + r.coordinates().version() + (r.scope().equals("compile") ? "" : "(" + r.scope() + ")"))
                .toList();
    }
}
