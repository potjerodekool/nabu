package io.github.potjerodekool.nabu.security.gate;

import io.github.potjerodekool.nabu.security.supply.KeyFiles;
import io.github.potjerodekool.nabu.security.supply.Signatures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DeploymentGateTest {

    private static final Instant NOW = Instant.parse("2026-12-31T10:00:00Z");

    @TempDir
    Path dir;

    private Path out;
    private Path privateKey;
    private String publicKey;

    private record Out(int code, String text) {
    }

    @BeforeEach
    void release() throws Exception {
        out = Files.createDirectories(dir.resolve("release"));
        final var keys = Files.createDirectories(dir.resolve("keys"));
        privateKey = keys.resolve("k.key");
        publicKey = KeyFiles.generate(privateKey, keys.resolve("k.pub"), dir.resolve("project"));
        final var record = Files.writeString(dir.resolve("record.json"), "{\"id\":\"X-1\",\"database_specific\":{\"severity\":\"HIGH\"},\"affected\":[{\"package\":"
                + "{\"ecosystem\":\"Maven\",\"name\":\"com.acme:lib\"},\"ranges\":[{\"type\":\"ECOSYSTEM\",\"events\":[{\"introduced\":\"0\"},{\"fixed\":\"2.0\"}]}]}]}");
        new io.github.potjerodekool.nabu.security.osv.OsvStore(dir.resolve("data")).importOsv(record, "test", "", NOW);
        sbom("3.0");
        sign(Files.writeString(out.resolve("app-1.0.jar"), "jar"));
        policy("");
    }

    private void sbom(final String library) throws Exception {
        sign(Files.writeString(out.resolve("app.cdx.json"), "{\"bomFormat\":\"CycloneDX\",\"metadata\":{\"component\":{\"name\":\"app\",\"version\":\"1.0\"}},"
                + "\"components\":[{\"type\":\"library\",\"name\":\"lib\",\"purl\":\"pkg:maven/com.acme/lib@" + library + "\"},"
                + "{\"type\":\"library\",\"name\":\"libgc\",\"purl\":\"pkg:generic/libgc\",\"properties\":[{\"name\":\"nabu:linked-into\",\"value\":\"x\"}]}]}"));
    }

    private void sign(final Path file) {
        Signatures.sign(file, KeyFiles.loadPrivate(privateKey.toString(), dir.resolve("project"), Map.of()), NOW);
    }

    private void policy(final String extra) throws Exception {
        Files.createDirectories(dir.resolve("project"));
        Files.writeString(dir.resolve("project").resolve("project.toml"),
                "[security]\n[security.signing]\ntrusted-keys = [\"" + publicKey + "\"]\n" + extra);
    }

    private Out gate() {
        final var bytes = new ByteArrayOutputStream();
        final var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        final int code = GateCommand.run("gate", List.of("deployment", "--artifacts", out.toString(), "--project", dir.resolve("project").toString(),
                "--data", dir.resolve("data").toString()), stream, stream, dir.resolve("home"), Map.of(), NOW, "0.1.0");
        return new Out(code, bytes.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aSignedReleaseWithItsSbomPasses() {
        final var result = gate();
        assertEquals(0, result.code(), result.text());
        assertTrue(result.text().contains("deployment gate: PASS"), result.text());
    }

    @Test
    void aChangedUnsignedOrUndescribedFileBlocks() throws Exception {
        Files.writeString(out.resolve("app-1.0.jar"), "other");
        Files.writeString(out.resolve("extra.sh"), "echo");
        final var result = gate();
        assertEquals(1, result.code(), result.text());
        assertTrue(result.text().contains("app-1.0.jar: changed"), result.text());
        assertTrue(result.text().contains("extra.sh: missing") && result.text().contains("no SBOM in the directory describes extra.sh"), result.text());
    }

    @Test
    void aVulnerabilityThatIsKnownNowBlocks() throws Exception {
        sbom("1.0");
        final var result = gate();
        assertEquals(1, result.code(), result.text());
        assertTrue(result.text().contains("FAIL: HIGH X-1"), result.text());
    }

    @Test
    void theProvenanceMustBeOfTheFile() throws Exception {
        policy("[security.gates.deployment]\nrequire-provenance = true\n");
        assertTrue(gate().text().contains("no provenance attests app-1.0.jar"));

        final var good = "{\"subject\":{\"artifacts\":[{\"path\":\"target/nabu/app-1.0.jar\",\"sha256\":\"" + Signatures.sha256(out.resolve("app-1.0.jar")) + "\"}]}}";
        sign(Files.writeString(out.resolve("app.provenance.json"), good));
        assertEquals(0, gate().code(), gate().text());

        sign(Files.writeString(out.resolve("app.provenance.json"), good.replaceAll("\"sha256\":\".{4}", "\"sha256\":\"0000")));
        final var result = gate();
        assertEquals(1, result.code(), result.text());
        assertTrue(result.text().contains("its SHA-256 differs"), result.text());
    }

    private Out manifests(final String content) throws Exception {
        final var k8s = Files.createDirectories(dir.resolve("k8s"));
        Files.writeString(k8s.resolve("app.yaml"), content);
        final var bytes = new ByteArrayOutputStream();
        final var stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        final int code = GateCommand.run("gate", List.of("deployment", "--manifests", k8s.toString(), "--project", dir.resolve("project").toString()),
                stream, stream, dir.resolve("home"), Map.of(), NOW, "0.1.0");
        return new Out(code, bytes.toString(StandardCharsets.UTF_8));
    }

    private static final String DIGEST = "@sha256:" + "a".repeat(64);

    @Test
    void everyImageOfTheManifestsIsPinned() throws Exception {
        final var pinned = """
                apiVersion: batch/v1
                kind: CronJob
                spec:
                  jobTemplate:
                    spec:
                      template:
                        spec:
                          initContainers: [{name: i, image: "busybox%1$s"}]
                          containers: [{name: a, image: "registry.example.com:5000/app:1.0%1$s"}]
                ---
                apiVersion: v1
                kind: Service
                """.formatted(DIGEST);
        final var passes = manifests(pinned);
        assertEquals(0, passes.code(), passes.text());
        assertTrue(passes.text().contains("2 images in the manifests"), passes.text());

        final var tag = manifests("{\"kind\": \"List\", \"items\": [{\"spec\": {\"containers\": [{\"image\": \"nginx:latest\"}, {\"name\": \"none\"}]}}]}");
        assertEquals(1, tag.code(), tag.text());
        assertTrue(tag.text().contains("nginx:latest is not pinned") && tag.text().contains("a container has no image"), tag.text());

        policy("[security.gates.deployment]\nrequire-image-digest = false\n");
        assertEquals(0, manifests("spec:\n  containers:\n    - image: nginx:latest\n").code());
    }

    @Test
    void whatCannotBeReadOrRunIsNotAPass() throws Exception {
        final var template = manifests("spec:\n  containers:\n    - image: {{ .Values.image }}\n");
        assertEquals(1, template.code(), template.text());
        assertTrue(template.text().contains("INCOMPLETE") && template.text().contains("render a template first"), template.text());
        assertTrue(manifests("kind: Service\n").text().contains("no container image is named"));
        assertTrue(manifests("x: !!java.net.URL [\"http://example.com\"]\n").text().contains("INCOMPLETE"));

        policy("[security.tools]\nmanifests = [\"trivy\"]\n");
        final var missing = manifests("spec:\n  containers:\n    - image: app" + DIGEST + "\n");
        assertEquals(1, missing.code(), missing.text());
        assertTrue(missing.text().contains("trivy is not installed"), missing.text());
    }

    @Test
    void withoutATrustedKeyNothingIsAccepted() throws Exception {
        Files.writeString(dir.resolve("project").resolve("project.toml"), "[security]\n");
        final var result = gate();
        assertEquals(1, result.code(), result.text());
        assertTrue(result.text().contains("signing.trusted-keys names no key"), result.text());
    }
}
