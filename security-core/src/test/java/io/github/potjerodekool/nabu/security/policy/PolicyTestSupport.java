package io.github.potjerodekool.nabu.security.policy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class PolicyTestSupport {

    private PolicyTestSupport() {
    }

    static Path write(final Path dir, final String name, final String text) {
        try {
            final var file = dir.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, text);
            return file;
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static PolicyLayer organization(final Path dir, final String body) {
        return PolicyParser.parse(LayerKind.ORGANIZATION, write(dir, "org-policy.toml", "[security]\nformat = 1\n" + body), true);
    }

    static PolicyLayer project(final Path dir, final String body) {
        return PolicyParser.parse(LayerKind.PROJECT, write(dir, "project.toml", "[java]\nmin = 21\n\n[security]\n" + body), false);
    }

    static PolicyLayer developer(final Path dir, final String body) {
        return PolicyParser.parse(LayerKind.DEVELOPER, write(dir, "security.toml", "[security]\nformat = 1\n" + body), true);
    }
}
