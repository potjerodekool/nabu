package io.github.potjerodekool.nabu.security.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogProvenanceTest {

    @TempDir
    Path dir;

    private Catalog load(final String provenance) throws IOException {
        final var file = dir.resolve("catalog.toml");
        Files.writeString(file, """
                format = 1
                [[tool]]
                id = "bundle"
                command = ["{input}"]
                [tool.provenance]
                %s
                [[tool.version]]
                version = "1"
                [[tool.version.artifact]]
                platform = "linux-x86_64"
                url = "https://example.invalid/python.tar.gz"
                sha256 = "%s"
                kind = "tar.gz"
                executable = "python/bin/python3"
                site-packages = "site"
                [[tool.version.artifact]]
                platform = "any"
                url = "https://files.pythonhosted.org/packages/Typing_Extensions-1.0-py3-none-any.whl"
                sha256 = "%s"
                kind = "wheel"
                into = "{site-packages}"
                [[tool.version.artifact]]
                platform = "any"
                url = "https://files.pythonhosted.org/packages/other-1.0-py3-none-any.whl"
                sha256 = "%s"
                kind = "wheel"
                into = "{site-packages}"
                """.formatted(provenance, "a".repeat(64), "b".repeat(64), "c".repeat(64)));
        return Catalog.load(file, Set.of());
    }

    @Test
    void publishersOfTheWheelsOfABundle() throws IOException {
        final var tool = load("""
                method = "pypi-attestation"
                signer = "https://github.com/o/r/.github/workflows/release.yml"
                [tool.provenance.publishers]
                typing-extensions = "https://github.com/python/typing_extensions"
                """).find("bundle");
        assertEquals(Map.of("typing-extensions", "https://github.com/python/typing_extensions"), tool.provenance().publishers());
        assertTrue(Catalog.describe(tool, Map.of()).contains("pypi-attestation (1 of 2 wheels signed, the others by hash)"));
    }

    @Test
    void publishersThatAreRefused() {
        for (final var provenance : new String[]{
                "method = \"checksums\"\n[tool.provenance.publishers]\nother = \"x\"",
                "method = \"pypi-attestation\"\nsigner = \"x\"\n[tool.provenance.publishers]\nOther_Name = \"x\"",
                "method = \"pypi-attestation\"\nsigner = \"x\"\n[tool.provenance.publishers]\nother = \"\"",
                "method = \"pypi-attestation\""}) {
            final var error = assertThrows(ToolException.class, () -> load(provenance), provenance);
            assertTrue(error.getMessage().contains("bundle.provenance."), error.getMessage());
        }
    }
}
