package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Lombok from Maven Central as annotation processor, the way a Maven build names it: on the class path as {@code provided} and in
 * {@code [annotation-processors]}. Needs the network: {@code -Dnabu.network.tests=true}. Lombok 1.18.48 is the version that works on
 * JDK 25 (1.18.36 does not); the test runs on the JDK that runs the build.
 */
@EnabledIfSystemProperty(named = "nabu.network.tests", matches = "true")
class LombokNetworkTest {

    @Test
    void dataGeneratesTheAccessorsThatTheProgramUses() throws Exception {
        // not @TempDir: Lombok keeps its own jar open in the JVM of the test, and Windows then cannot delete the cache
        final Path dir = Files.createTempDirectory("nabu-lombok");
        final Path ws = Files.createDirectories(dir.resolve("ws"));
        Files.writeString(ws.resolve("project.toml"), "[workspace]\nmembers = [\"app\"]\n\n[java]\nmin = 21\n\n[repositories]\ncentral = \"https://repo1.maven.org/maven2\"\n");
        Files.createDirectories(ws.resolve("app/src/main/java/app"));
        Files.writeString(ws.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1\"\nmain = \"app.Main\"\n\n[dependencies]\n"
                + "\"org.projectlombok:lombok\" = { version = \"1.18.48\", scope = \"provided\" }\n\n[annotation-processors]\n"
                + "\"org.projectlombok:lombok\" = { version = \"1.18.48\" }\n");
        Files.writeString(ws.resolve("app/src/main/java/app/Main.java"), "package app;\nimport lombok.Data;\npublic class Main {\n"
                + "  @Data static class Dog { private String name; private int age; }\n"
                + "  public static void main(String[] args) { Dog d = new Dog(); d.setName(\"Rex\"); d.setAge(3); System.out.println(d); }\n}\n");
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final String cache = System.getProperty("nabu.test.cache");
        final int code = new BuildCommand(ws, cache != null ? Path.of(cache) : dir.resolve("cache"), new Transport.Default(),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8)).execute(List.of("run"));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8) + err.toString(StandardCharsets.UTF_8));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Main.Dog(name=Rex, age=3)"), out.toString(StandardCharsets.UTF_8));
    }
}
