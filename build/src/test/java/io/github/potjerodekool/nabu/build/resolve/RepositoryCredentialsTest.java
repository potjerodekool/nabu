package io.github.potjerodekool.nabu.build.resolve;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class RepositoryCredentialsTest {

    @TempDir
    Path directory;

    @Test
    void aUsernameAndPasswordGiveBasicAndATokenGivesBearer() throws IOException {
        final var credentials = RepositoryCredentials.load(settings("""
                [repository.acme]
                username = "deploy"
                password = "s3cret"

                [repository.internal]
                token = "abc"
                """), Map.of());

        assertEquals("Basic " + Base64.getEncoder().encodeToString("deploy:s3cret".getBytes(StandardCharsets.UTF_8)),
                credentials.forRepository("acme").orElseThrow().authorization());
        assertEquals("Bearer abc", credentials.forRepository("internal").orElseThrow().authorization());
        assertEquals(Optional.empty(), credentials.forRepository("central"));
    }

    @Test
    void aValueIsReadFromTheEnvironmentWhenTheRepositoryIsUsed() throws IOException {
        final var file = settings("""
                [repository.acme]
                token = "${env:ACME_TOKEN}"

                [repository.other]
                token = "${env:NOT_SET}"
                """);

        final var credentials = RepositoryCredentials.load(file, Map.of("ACME_TOKEN", "from-env"));

        assertEquals("Bearer from-env", credentials.forRepository("acme").orElseThrow().authorization());
        final var e = assertThrows(ResolveException.class, () -> credentials.forRepository("other"));
        assertTrue(e.getMessage().contains("NOT_SET") && e.getMessage().contains("[repository.other]"), e.getMessage());
    }

    @Test
    void theEnvironmentWinsOverTheFile() throws IOException {
        final var credentials = RepositoryCredentials.load(settings("""
                [repository.acme-releases]
                username = "file"
                password = "file"
                """), Map.of("NABU_REPOSITORY_ACME_RELEASES_TOKEN", "env"));

        assertEquals("Bearer env", credentials.forRepository("acme-releases").orElseThrow().authorization());
    }

    @Test
    void theEnvironmentAloneIsEnough() {
        final var credentials = RepositoryCredentials.load(directory.resolve("missing.toml"),
                Map.of("NABU_REPOSITORY_ACME_USERNAME", "u", "NABU_REPOSITORY_ACME_PASSWORD", "p"));

        assertEquals("Basic " + Base64.getEncoder().encodeToString("u:p".getBytes(StandardCharsets.UTF_8)),
                credentials.forRepository("acme").orElseThrow().authorization());
    }

    @Test
    void anIncompleteOrDoubleLoginIsRefused() throws IOException {
        assertThrows(ResolveException.class, () -> RepositoryCredentials.load(settings("""
                [repository.acme]
                username = "deploy"
                """), Map.of()));
        assertThrows(ResolveException.class, () -> RepositoryCredentials.load(settings("""
                [repository.acme]
                username = "deploy"
                password = "p"
                token = "t"
                """), Map.of()));
        final var fromEnvironment = RepositoryCredentials.load(null, Map.of("NABU_REPOSITORY_ACME_PASSWORD", "p"));
        assertThrows(ResolveException.class, () -> fromEnvironment.forRepository("acme"));
    }

    @Test
    void anUnknownKeyOrAWrongTypeIsRefused() throws IOException {
        final var unknown = assertThrows(ResolveException.class, () -> RepositoryCredentials.load(settings("""
                [repository.acme]
                user = "deploy"
                """), Map.of()));
        assertTrue(unknown.getMessage().contains("unknown key user"), unknown.getMessage());
        assertThrows(ResolveException.class, () -> RepositoryCredentials.load(settings("""
                [repository.acme]
                token = 42
                """), Map.of()));
        assertThrows(ResolveException.class, () -> RepositoryCredentials.load(settings("repository = 1\n"), Map.of()));
    }

    @Test
    void aPasswordInAFileThatOthersCanReadIsAWarning() throws IOException {
        final var file = settings("""
                [repository.acme]
                token = "literal"
                """);
        if (Files.getFileAttributeView(file, java.nio.file.attribute.PosixFileAttributeView.class) == null) {
            return; // not a POSIX file system (Windows)
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(1, RepositoryCredentials.load(file, Map.of()).warnings().size());

        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertEquals(0, RepositoryCredentials.load(file, Map.of()).warnings().size());

        final var fromEnvironment = settings("""
                [repository.acme]
                token = "${env:ACME_TOKEN}"
                """);
        Files.setPosixFilePermissions(fromEnvironment, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(0, RepositoryCredentials.load(fromEnvironment, Map.of()).warnings().size(), "a reference to the environment is no secret");
    }

    @Test
    void aLoginDoesNotShowItsSecret() {
        assertFalse(new RepositoryCredentials.Login("deploy", "s3cret", null).toString().contains("s3cret"));
        assertFalse(new RepositoryCredentials.Login(null, null, "t0ken").toString().contains("t0ken"));
    }

    @Test
    void theNameInTheEnvironmentIsInCapitalsWithUnderscores() {
        assertEquals("ACME_RELEASES_2", RepositoryCredentials.environmentName("acme-releases.2"));
    }

    private Path settings(final String text) throws IOException {
        return Files.writeString(directory.resolve("settings-" + System.nanoTime() + ".toml"), text);
    }
}
