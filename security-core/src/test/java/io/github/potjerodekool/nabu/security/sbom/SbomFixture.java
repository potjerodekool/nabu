package io.github.potjerodekool.nabu.security.sbom;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** A project on disk: project.toml, two modules and a nabu.lock. */
final class SbomFixture {

    static final String H1 = "1".repeat(64);
    static final String H2 = "2".repeat(64);
    static final String H3 = "3".repeat(64);
    static final String H4 = "4".repeat(64);
    static final String H5 = "5".repeat(64);
    static final String H6 = "6".repeat(64);

    static final String LOCK = "# nabu.lock: written by nabu build. Commit it.\nformat 1\n\n"
            + "module com.example.core\ndeclared " + "a".repeat(64) + "\n"
            + "artifact com.google.guava:guava:32.1.3-jre compile " + H1 + "\n"
            + "artifact org.slf4j:slf4j-api:2.0.9 runtime " + H2 + "\n"
            + "artifact org.example:lib:1.0:sources@jar provided " + H3 + "\n"
            + "artifact org.example:data:2.0@zip compile " + H4 + "\n"
            + "artifact org.junit.jupiter:junit-jupiter:5.11.4 test " + H5 + "\n\n"
            + "module com.example.core:processors\ndeclared " + "b".repeat(64) + "\n"
            + "artifact org.example:processor:1.5 compile " + H6 + "\n\n"
            + "module com.example.app\ndeclared " + "c".repeat(64) + "\n"
            + "artifact com.google.guava:guava:32.1.3-jre compile " + H1 + "\n";

    private SbomFixture() {
    }

    static Path project(final Path dir) {
        return project(dir, LOCK, "");
    }

    static Path project(final Path dir, final String lock, final String appExtra) {
        try {
            Files.createDirectories(dir.resolve("core"));
            Files.createDirectories(dir.resolve("app"));
            Files.writeString(dir.resolve("project.toml"), "[workspace]\nmembers = [\"core\", \"app\"]\n");
            Files.writeString(dir.resolve("core").resolve("module.toml"), "[module]\nname = \"com.example.core\"\nversion = \"1.2.0\"\n");
            Files.writeString(dir.resolve("app").resolve("module.toml"), "[module]\nname = \"com.example.app\"\nversion = \"0.3.0\"\nmain = \"com.example.app.Main\"\n\n"
                    + "[dependencies]\n\"module:com.example.core\" = {}\n" + appExtra);
            if (lock != null) {
                Files.writeString(dir.resolve("nabu.lock"), lock);
            }
            return dir;
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
