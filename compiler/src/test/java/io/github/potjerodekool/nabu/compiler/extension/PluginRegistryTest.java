package io.github.potjerodekool.nabu.compiler.extension;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PluginRegistryTest {

    private static final String COMPILER_PLUGIN_ID = "io.github.potjerodekool.nabu.compiler";

    @TempDir
    Path directory;

    @Test
    void theIdIsTheTextOfTheIdElementOnly() {
        final var descriptor = parse("""
                <?xml version="1.0" encoding="UTF-8" ?>
                <plugin>
                    <id>
                        io.github.example.plugin
                    </id>
                    <version>1.2.0</version>
                    <description>An example</description>
                    <extensions>
                        <code-transformer implementationClass="example.Transformer" minJdk="21"/>
                        <backend implementationClass="example.Backend" name="EXAMPLE"/>
                    </extensions>
                </plugin>
                """);

        assertEquals("io.github.example.plugin", descriptor.id());
        assertEquals("1.2.0", descriptor.version());
        assertEquals(2, descriptor.extensions().size());
        assertEquals("code-transformer", descriptor.extensions().get(0).name());
        assertEquals(Map.of("implementationClass", "example.Transformer", "minJdk", "21"), descriptor.extensions().get(0).attributes());
        assertEquals("EXAMPLE", descriptor.extensions().get(1).attributes().get("name"));
    }

    @Test
    void anIdAfterTheExtensionsCounts() {
        final var descriptor = parse("<plugin><extensions><backend implementationClass=\"a.B\"/></extensions><id>late</id></plugin>");

        assertEquals("late", descriptor.id());
        assertEquals(1, descriptor.extensions().size());
    }

    @Test
    void aPluginWithoutIdIsRefused() {
        final var e = assertThrows(PluginException.class, () -> parse("<plugin><version>1</version></plugin>"));
        assertTrue(e.getMessage().contains("no <id>"), e.getMessage());
    }

    @Test
    void aDoctypeIsRefused() {
        assertThrows(PluginException.class, () -> parse("""
                <?xml version="1.0"?>
                <!DOCTYPE plugin [<!ENTITY x SYSTEM "file:///etc/passwd">]>
                <plugin><id>&x;</id></plugin>
                """));
    }

    @Test
    void aPluginOfThePluginPathLoadsItsLibraries() throws IOException {
        final var lib = jar("lib.jar", Map.of(), Map.of("test/plugin/Base", classBytes("test/plugin/Base", "java/lang/Object")));
        final var plugin = jar("plugin.jar",
                Map.of("plugin.xml", pluginXml("io.github.example.plugin", "<test-ext implementationClass=\"test.plugin.Extension\"/>")),
                Map.of("test/plugin/Extension", classBytes("test/plugin/Extension", "test/plugin/Base")));
        final var registry = new PluginRegistry(null);

        registry.loadPlugins(List.of(plugin, lib));

        assertEquals(List.of(), registry.getErrors());
        final var extensions = registry.getExtensions("test-ext");
        assertEquals(1, extensions.size());
        assertEquals("io.github.example.plugin", extensions.getFirst().getPluginId());
        final var instance = registry.createExtension(extensions.getFirst(), Object.class, null);
        assertEquals("test.plugin.Extension", instance.getClass().getName());
        assertEquals("test.plugin.Base", instance.getClass().getSuperclass().getName());
        assertSame(instance, registry.createExtension(extensions.getFirst(), Object.class, null));
    }

    @Test
    void thePluginPathWinsOverTheClassPathAndTheUserDirectory() throws IOException {
        final var plugin = jar("compiler-override.jar",
                Map.of("plugin.xml", pluginXml(COMPILER_PLUGIN_ID, "<test-ext implementationClass=\"x.Y\"/>")), Map.of());
        final var userDirectory = Files.createDirectories(directory.resolve("user-plugins"));
        Files.copy(jar("other.jar", Map.of("plugin.xml", pluginXml("io.github.example.user", "<user-ext implementationClass=\"x.Z\"/>")), Map.of()),
                userDirectory.resolve("other.jar"));
        Files.copy(jar("same.jar", Map.of("plugin.xml", pluginXml(COMPILER_PLUGIN_ID, "<user-ext implementationClass=\"x.W\"/>")), Map.of()),
                userDirectory.resolve("same.jar"));
        final var registry = new PluginRegistry(userDirectory);

        registry.loadPlugins(List.of(plugin));

        assertEquals(List.of(), registry.getErrors());
        assertEquals(plugin.toString(), registry.getLoadedPlugins().get(COMPILER_PLUGIN_ID));
        assertEquals(1, registry.getExtensions("test-ext").size());
        assertTrue(registry.getExtensions("backend").stream().noneMatch(e -> COMPILER_PLUGIN_ID.equals(e.getPluginId())),
                "the extensions of the compiler's own plugin.xml are not registered a second time");
        assertEquals(List.of("x.Z"), registry.getExtensions("user-ext").stream().map(PluginExtension::getImplementationClass).toList());
    }

    @Test
    void aPluginOnTheClassPathIsLoadedOnce() {
        final var registry = new PluginRegistry(null);

        registry.loadPlugins(List.of());

        assertTrue(registry.getLoadedPlugins().containsKey(COMPILER_PLUGIN_ID), registry.getLoadedPlugins().toString());
        assertEquals(1, registry.getExtensions("backend").stream()
                .filter(e -> "ASM".equals(e.getAttribute("name"))).count());
    }

    @Test
    void aMissingOrBrokenJarOfThePluginPathIsAnError() throws IOException {
        final var broken = Files.writeString(directory.resolve("broken.jar"), "not a jar");
        final var badXml = jar("bad-xml.jar", Map.of("plugin.xml", "<plugin><id>x</id>"), Map.of());
        final var registry = new PluginRegistry(null);

        registry.loadPlugins(List.of(directory.resolve("missing.jar"), broken, badXml));

        final var errors = registry.getErrors();
        assertEquals(3, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("missing.jar") && errors.get(0).contains("is not a file"), errors.get(0));
        assertTrue(errors.get(1).contains("broken.jar") && errors.get(1).contains("cannot be read"), errors.get(1));
        assertTrue(errors.get(2).contains("bad-xml.jar") && errors.get(2).contains("plugin.xml cannot be read"), errors.get(2));
    }

    @Test
    void aPluginPathWithoutPluginIsAnError() throws IOException {
        final var lib = jar("lib.jar", Map.of(), Map.of("test/plugin/Base", classBytes("test/plugin/Base", "java/lang/Object")));
        final var registry = new PluginRegistry(null);

        registry.loadPlugins(List.of(lib));

        assertEquals(1, registry.getErrors().size());
        assertTrue(registry.getErrors().getFirst().contains("has a plugin.xml"), registry.getErrors().getFirst());
    }

    @Test
    void aBrokenPluginInTheUserDirectoryDoesNotStopTheOthers() throws IOException {
        final var userDirectory = Files.createDirectories(directory.resolve("user-plugins"));
        Files.writeString(userDirectory.resolve("a-broken.jar"), "not a jar");
        Files.copy(jar("no-descriptor.jar", Map.of("readme.txt", "hello"), Map.of()), userDirectory.resolve("b-no-descriptor.jar"));
        Files.copy(jar("good.jar", Map.of("plugin.xml", pluginXml("io.github.example.good", "<user-ext implementationClass=\"x.Z\"/>")), Map.of()),
                userDirectory.resolve("c-good.jar"));
        final var registry = new PluginRegistry(userDirectory);

        registry.loadPlugins(List.of());

        assertEquals(List.of(), registry.getErrors());
        assertTrue(registry.getLoadedPlugins().containsKey("io.github.example.good"));
        assertEquals(1, registry.getExtensions("user-ext").size());
    }

    @Test
    void aMissingClassNamesThePlugin() throws IOException {
        final var plugin = jar("plugin.jar",
                Map.of("plugin.xml", pluginXml("io.github.example.missing", "<test-ext implementationClass=\"test.plugin.Missing\"/>")), Map.of());
        final var registry = new PluginRegistry(null);
        registry.loadPlugins(List.of(plugin));

        final var extension = registry.getExtensions("test-ext").getFirst();
        final var e = assertThrows(PluginException.class, () -> registry.createExtension(extension, Object.class, null));

        assertTrue(e.getMessage().contains("io.github.example.missing") && e.getMessage().contains("test.plugin.Missing"), e.getMessage());
    }

    @Test
    void thePluginPathIsSplitOnThePathSeparator() {
        final var separator = java.io.File.pathSeparator;

        assertEquals(List.of(Path.of("a.jar"), Path.of("b.jar")), PluginRegistry.splitPath("a.jar" + separator + separator + "b.jar" + separator));
    }

    private static PluginDescriptor parse(final String xml) {
        return PluginDescriptor.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), "test");
    }

    private static String pluginXml(final String id, final String extensions) {
        return "<plugin><id>" + id + "</id><version>1.0</version><extensions>" + extensions + "</extensions></plugin>";
    }

    /** A public class with a public constructor without parameters. */
    private static byte[] classBytes(final String internalName, final String superName) {
        final var writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, superName, null);
        final var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private Path jar(final String name, final Map<String, String> resources, final Map<String, byte[]> classes) throws IOException {
        final var jar = Files.createDirectories(directory.resolve("jars")).resolve(name);
        final var entries = new LinkedHashMap<String, byte[]>();
        resources.forEach((path, text) -> entries.put(path, text.getBytes(StandardCharsets.UTF_8)));
        classes.forEach((internalName, bytes) -> entries.put(internalName + ".class", bytes));
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (final var entry : entries.entrySet()) {
                out.putNextEntry(new JarEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return jar;
    }
}
