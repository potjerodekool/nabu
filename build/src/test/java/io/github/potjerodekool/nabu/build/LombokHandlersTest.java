package io.github.potjerodekool.nabu.build;

import io.github.potjerodekool.nabu.build.resolve.Transport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Lombok handlers of the Nabu compiler (Getter, Setter, Data, the constructors) give the class real members: the
 * class file has them, not only the type checker. The Lombok that is used here is a jar with the annotation types and the
 * {@code Automatic-Module-Name: lombok} that the compiler looks for (the real Lombok is an annotation processor on javac).
 * A module with a Nabu source is compiled by the Nabu compiler, also its Java sources.
 */
class LombokHandlersTest {

    @TempDir
    Path dir;

    private Path ws;

    @BeforeEach
    void setUp() throws Exception {
        final Path repo = Files.createDirectories(dir.resolve("repo"));
        ws = Files.createDirectories(dir.resolve("ws"));

        // the annotation types of Lombok
        final Path source = Files.createDirectories(dir.resolve("lombok-src/lombok"));
        Files.writeString(source.resolve("AccessLevel.java"), "package lombok; public enum AccessLevel { PUBLIC, PROTECTED, PACKAGE, PRIVATE }\n");
        for (final String name : List.of("Setter", "Data", "Value", "With", "NonNull", "NonFinal", "Synchronized", "Helper", "StandardException", "Jacksonized", "val", "UtilityClass", "SneakyThrows")) {
            Files.writeString(source.resolve(name + ".java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface " + name + " {}\n");
        }
        Files.writeString(source.resolve("FieldDefaults.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface FieldDefaults { AccessLevel level() default AccessLevel.PACKAGE; boolean makeFinal() default false; }");
        Files.writeString(source.resolve("SneakyThrows.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface SneakyThrows { Class<? extends Throwable>[] value() default {}; }");
        final Path experimental = Files.createDirectories(dir.resolve("lombok-src/lombok/experimental"));
        Files.writeString(experimental.resolve("Tolerate.java"), "package lombok.experimental; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Tolerate { }");
        Files.writeString(experimental.resolve("WithBy.java"), "package lombok.experimental; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface WithBy { }");
        Files.writeString(experimental.resolve("Accessors.java"), "package lombok.experimental; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Accessors { boolean fluent() default false; boolean chain() default false; String[] prefix() default {}; }");
        Files.writeString(source.resolve("Builder.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Builder { AccessLevel access() default AccessLevel.PUBLIC; String builderClassName() default \"\"; String builderMethodName() default \"builder\"; String buildMethodName() default \"build\"; String setterPrefix() default \"\"; boolean toBuilder() default false; @interface ObtainVia { String field() default \"\"; String method() default \"\"; boolean isStatic() default false; } @interface Default {} }");
        Files.writeString(source.resolve("SuperBuilder.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface SuperBuilder { boolean toBuilder() default false; }");
        Files.writeString(source.resolve("FieldNameConstants.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface FieldNameConstants { boolean asEnum() default false; String innerTypeName() default \"\"; boolean onlyExplicitlyIncluded() default false; @interface Include {} @interface Exclude {} }");
        Files.writeString(source.resolve("Singular.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Singular { String value() default \"\"; }");
        Files.writeString(source.resolve("ToString.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface ToString { String[] exclude() default {}; String[] of() default {}; boolean callSuper() default false; boolean includeFieldNames() default true; boolean onlyExplicitlyIncluded() default false; @interface Exclude {} @interface Include {} }");
        Files.writeString(source.resolve("EqualsAndHashCode.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface EqualsAndHashCode { String[] exclude() default {}; String[] of() default {}; boolean callSuper() default false; boolean onlyExplicitlyIncluded() default false; @interface Exclude {} @interface Include {} }");
        for (final String name : List.of("NoArgsConstructor", "RequiredArgsConstructor", "AllArgsConstructor")) {
            Files.writeString(source.resolve(name + ".java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface " + name + " { AccessLevel access() default AccessLevel.PUBLIC; String staticName() default \"\"; boolean force() default false; }");
        }
        Files.writeString(source.resolve("Locked.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Locked { String value() default \"\"; @interface Read { String value() default \"\"; } @interface Write { String value() default \"\"; } }");
        Files.writeString(source.resolve("CustomLog.java"), "package lombok; public @interface CustomLog {}");
        Files.writeString(experimental.resolve("Delegate.java"), "package lombok.experimental; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Delegate { Class<?>[] types() default {}; Class<?>[] excludes() default {}; }");
        Files.writeString(experimental.resolve("ExtensionMethod.java"), "package lombok.experimental; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface ExtensionMethod { Class<?>[] value(); boolean suppressBaseMethods() default true; }");
        Files.writeString(source.resolve("Cleanup.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Cleanup { String value() default \"close\"; }");
        Files.writeString(source.resolve("Getter.java"), "package lombok; import java.lang.annotation.*; @Retention(RetentionPolicy.SOURCE) public @interface Getter { AccessLevel value() default AccessLevel.PUBLIC; boolean lazy() default false; }\n");
        // the annotations of the loggers, and a small slf4j
        final Path extern = Files.createDirectories(dir.resolve("lombok-src/lombok/extern/slf4j"));
        Files.writeString(extern.resolve("Slf4j.java"), "package lombok.extern.slf4j; public @interface Slf4j {}");
        final Path jul = Files.createDirectories(dir.resolve("lombok-src/lombok/extern/java"));
        Files.writeString(jul.resolve("Log.java"), "package lombok.extern.java; public @interface Log {}");
        final Path flogger = Files.createDirectories(dir.resolve("lombok-src/lombok/extern/flogger"));
        Files.writeString(flogger.resolve("Flogger.java"), "package lombok.extern.flogger; public @interface Flogger {}");
        final Path floggerLib = Files.createDirectories(dir.resolve("lombok-src/com/google/common/flogger"));
        Files.writeString(floggerLib.resolve("FluentLogger.java"), "package com.google.common.flogger; public class FluentLogger { public static FluentLogger forEnclosingClass() { return new FluentLogger(); } public String hello() { return \"flogger\"; } }");
        final Path slf4j = Files.createDirectories(dir.resolve("lombok-src/org/slf4j"));
        Files.writeString(slf4j.resolve("Logger.java"), "package org.slf4j; public class Logger { private final String name; Logger(String name) { this.name = name; } public String getName() { return name; } }");
        Files.writeString(slf4j.resolve("LoggerFactory.java"), "package org.slf4j; public class LoggerFactory { public static Logger getLogger(Class<?> c) { return new Logger(c.getName()); } public static Logger getLogger(String n) { return new Logger(\"by name \" + n); } }");
        final Path classes = Files.createDirectories(dir.resolve("lombok-classes"));
        final var files = Files.walk(dir.resolve("lombok-src")).filter(f -> f.toString().endsWith(".java")).map(Path::toString).toList();
        final var args = new java.util.ArrayList<String>(List.of("-d", classes.toString()));
        args.addAll(files);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(new String[0])));

        final Path artifact = Files.createDirectories(repo.resolve("lombok/lombok/1"));
        final Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Automatic-Module-Name", "lombok");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(artifact.resolve("lombok-1.jar")), manifest)) {
            for (final Path file : Files.walk(classes).filter(Files::isRegularFile).toList()) {
                jar.putNextEntry(new ZipEntry(classes.relativize(file).toString().replace('\\', '/')));
                jar.write(Files.readAllBytes(file));
                jar.closeEntry();
            }
        }
        Files.writeString(artifact.resolve("lombok-1.pom"), "<project><groupId>lombok</groupId><artifactId>lombok</artifactId><version>1</version></project>");
        for (final String name : List.of("lombok-1.jar", "lombok-1.pom")) {
            Files.writeString(artifact.resolve(name + ".sha256"), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(artifact.resolve(name)))));
        }

        Files.writeString(ws.resolve("project.toml"), "[workspace]\nmembers = [\"app\"]\n\n[java]\nmin = 21\n\n[repositories]\nlocal = \"" + repo.toUri() + "\"\n");
    }

    private void java(final String name, final String code) throws Exception {
        final Path file = ws.resolve("app/src/main/java/app").resolve(name + ".java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "package app;\nimport lombok.*;\nimport java.util.*;\n" + code + "\n");
    }

    private URLClassLoader build() throws Exception {
        Files.createDirectories(ws.resolve("app/src/main/nabu/app"));
        Files.writeString(ws.resolve("app/src/main/nabu/app/Marker.nabu"), "package app;\n\npublic class Marker {\n}\n");
        Files.writeString(ws.resolve("app/module.toml"), "[module]\nname = \"app\"\nversion = \"1\"\n\n[dependencies]\n\"lombok:lombok\" = { version = \"1\" }\n");
        final var outcome = new WorkspaceBuilder(dir.resolve("cache"), new Transport.Default())
                .build(ws.resolve("project.toml"), List.of(), WorkspaceBuilder.Options.defaults());
        // the jar of the fake lombok has the slf4j classes that the loggers of the tests use
        return new URLClassLoader(new URL[]{
                outcome.modules().get(0).jar().toUri().toURL(),
                dir.resolve("repo/lombok/lombok/1/lombok-1.jar").toUri().toURL()});
    }

    @Test
    void getterAndSetterAreInTheClass() throws Exception {
        java("Dog", "@Getter @Setter public class Dog { private String name; private boolean good; private final int legs = 4; }");
        try (URLClassLoader loader = build()) {
            final Class<?> dog = loader.loadClass("app.Dog");
            final Object d = dog.getConstructor().newInstance();
            dog.getMethod("setName", String.class).invoke(d, "Rex");
            dog.getMethod("setGood", boolean.class).invoke(d, true);
            assertEquals("Rex", dog.getMethod("getName").invoke(d));
            assertEquals(true, dog.getMethod("isGood").invoke(d));
            assertEquals(4, dog.getMethod("getLegs").invoke(d));
            assertThrows(NoSuchMethodException.class, () -> dog.getMethod("setLegs", int.class), "no setter for a final field");
        }
    }

    @Test
    void dataHasAccessorsAndAConstructorForTheFinalFields() throws Exception {
        java("Cat", "@Data public class Cat { private final String id; private String name; }");
        try (URLClassLoader loader = build()) {
            final Class<?> cat = loader.loadClass("app.Cat");
            assertEquals(1, cat.getDeclaredConstructors().length);
            final Object c = cat.getConstructor(String.class).newInstance("c1");
            cat.getMethod("setName", String.class).invoke(c, "Tom");
            assertEquals("c1", cat.getMethod("getId").invoke(c));
            assertEquals("Tom", cat.getMethod("getName").invoke(c));
            assertThrows(NoSuchMethodException.class, () -> cat.getMethod("setId", String.class));
        }
    }

    @Test
    void allArgsConstructorTakesAllFieldsAndTheClassHasNoOtherConstructor() throws Exception {
        java("Bird", "@AllArgsConstructor @Getter public class Bird { private String name; private int wings; }");
        try (URLClassLoader loader = build()) {
            final Class<?> bird = loader.loadClass("app.Bird");
            assertEquals(1, bird.getDeclaredConstructors().length, "the default constructor of the compiler is gone");
            final Object b = bird.getConstructor(String.class, int.class).newInstance("Tweety", 2);
            assertEquals("Tweety", bird.getMethod("getName").invoke(b));
            assertEquals(2, bird.getMethod("getWings").invoke(b));
        }
    }

    @Test
    void requiredArgsConstructorSkipsFieldsWithAnInitializerAndRunsTheInitializers() throws Exception {
        java("Fish", "@RequiredArgsConstructor @Getter public class Fish { private final String name; private final int fins = 2; private List<String> tags = new ArrayList<>(); private int size = 5; }");
        try (URLClassLoader loader = build()) {
            final Class<?> fish = loader.loadClass("app.Fish");
            final Object f = fish.getConstructor(String.class).newInstance("Nemo");
            assertEquals("Nemo", fish.getMethod("getName").invoke(f));
            assertEquals(2, fish.getMethod("getFins").invoke(f));
            assertEquals(5, fish.getMethod("getSize").invoke(f));
            assertEquals(List.of(), fish.getMethod("getTags").invoke(f), "the initializer of a field ran");
        }
    }

    @Test
    void noArgsConstructorAndAnAccessLevel() throws Exception {
        java("Ant", "@NoArgsConstructor @Getter(AccessLevel.PROTECTED) public class Ant { private String colony = \"c\"; }");
        try (URLClassLoader loader = build()) {
            final Class<?> ant = loader.loadClass("app.Ant");
            assertNotNull(ant.getConstructor().newInstance());
            assertTrue(Modifier.isProtected(ant.getDeclaredMethod("getColony").getModifiers()));
        }
    }

    @Test
    void valueHasGettersAndAConstructorForAllFieldsAndNoSetters() throws Exception {
        java("Point", "@Value public class Point { int x; int y; String label = \"p\"; }");
        try (URLClassLoader loader = build()) {
            final Class<?> point = loader.loadClass("app.Point");
            assertEquals(1, point.getDeclaredConstructors().length);
            final Object p = point.getConstructor(int.class, int.class).newInstance(3, 4);
            assertEquals(3, point.getMethod("getX").invoke(p));
            assertEquals(4, point.getMethod("getY").invoke(p));
            assertEquals("p", point.getMethod("getLabel").invoke(p), "a field with an initializer is not a parameter");
            assertThrows(NoSuchMethodException.class, () -> point.getMethod("setX", int.class));
        }
    }

    @Test
    void getterAndSetterOnASingleField() throws Exception {
        java("Mouse", "public class Mouse { @Getter @Setter private String name; @Getter private int age; private int secret; @Setter private final int id = 1; }");
        try (URLClassLoader loader = build()) {
            final Class<?> mouse = loader.loadClass("app.Mouse");
            final Object m = mouse.getConstructor().newInstance();
            mouse.getMethod("setName", String.class).invoke(m, "Mickey");
            assertEquals("Mickey", mouse.getMethod("getName").invoke(m));
            assertEquals(0, mouse.getMethod("getAge").invoke(m));
            assertThrows(NoSuchMethodException.class, () -> mouse.getMethod("setAge", int.class));
            assertThrows(NoSuchMethodException.class, () -> mouse.getMethod("getSecret"));
            assertThrows(NoSuchMethodException.class, () -> mouse.getMethod("setId", int.class), "no setter for a final field");
        }
    }

    @Test
    void withReturnsACopyWithOneFieldReplaced() throws Exception {
        java("Rabbit", "@AllArgsConstructor @Getter public class Rabbit { @With private final String name; @With private final int age; private final String note; }");
        try (URLClassLoader loader = build()) {
            final Class<?> rabbit = loader.loadClass("app.Rabbit");
            final Object r = rabbit.getConstructor(String.class, int.class, String.class).newInstance("Bugs", 3, "n");
            final Object older = rabbit.getMethod("withAge", int.class).invoke(r, 4);
            assertNotSame(r, older);
            assertEquals("Bugs", rabbit.getMethod("getName").invoke(older));
            assertEquals(4, rabbit.getMethod("getAge").invoke(older));
            assertEquals("n", rabbit.getMethod("getNote").invoke(older));
            assertEquals(3, rabbit.getMethod("getAge").invoke(r), "the original is not changed");
            assertEquals("Elmer", rabbit.getMethod("getName").invoke(rabbit.getMethod("withName", String.class).invoke(r, "Elmer")));
            assertThrows(NoSuchMethodException.class, () -> rabbit.getMethod("withNote", String.class));
        }
    }

    @Test
    void nonNullFieldsAreCheckedInTheConstructorTheSetterAndWith() throws Exception {
        java("Goat", "@AllArgsConstructor @Setter @With public class Goat { @NonNull private String name; private String note; }");
        try (URLClassLoader loader = build()) {
            final Class<?> goat = loader.loadClass("app.Goat");
            final var e1 = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> goat.getConstructor(String.class, String.class).newInstance(null, "n"));
            assertEquals("name is marked non-null but is null", e1.getCause().getMessage());
            assertInstanceOf(NullPointerException.class, e1.getCause());
            final Object g = goat.getConstructor(String.class, String.class).newInstance("Billy", null);
            goat.getMethod("setName", String.class).invoke(g, "Nanny");
            final var e2 = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> goat.getMethod("setName", String.class).invoke(g, new Object[]{null}));
            assertInstanceOf(NullPointerException.class, e2.getCause());
            assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> goat.getMethod("withName", String.class).invoke(g, new Object[]{null}));
            goat.getMethod("setNote", String.class).invoke(g, new Object[]{null});
        }
    }

    @Test
    void slf4jGivesTheClassALogField() throws Exception {
        java("Crow", "@lombok.extern.slf4j.Slf4j public class Crow { public String who() { return log.getName(); } }");
        try (URLClassLoader loader = build()) {
            final Class<?> crow = loader.loadClass("app.Crow");
            assertEquals("app.Crow", crow.getMethod("who").invoke(crow.getConstructor().newInstance()));
            assertTrue(Modifier.isStatic(crow.getDeclaredField("log").getModifiers()));
        }
    }

    @Test
    void javaUtilLoggingLogUsesTheNameOfTheClass() throws Exception {
        java("Hen", "@lombok.extern.java.Log public class Hen { public String who() { return log.getName(); } }");
        try (URLClassLoader loader = build()) {
            final Class<?> hen = loader.loadClass("app.Hen");
            assertEquals("app.Hen", hen.getMethod("who").invoke(hen.getConstructor().newInstance()));
        }
    }

    @Test
    void toStringEqualsAndHashCode() throws Exception {
        java("Pig", "@ToString @EqualsAndHashCode @AllArgsConstructor public class Pig { String name; int age; double weight; long[] ids; transient int skipped; static int count; }");
        try (URLClassLoader loader = build()) {
            final Class<?> pig = loader.loadClass("app.Pig");
            final var constructor = pig.getDeclaredConstructor(String.class, int.class, double.class, long[].class, int.class);
            final Object a = constructor.newInstance("Babe", 2, 1.5, new long[]{1, 2}, 7);
            final Object b = constructor.newInstance("Babe", 2, 1.5, new long[]{1, 2}, 8);
            final Object c = constructor.newInstance("Wilbur", 2, 1.5, new long[]{1, 2}, 7);
            assertEquals("Pig(name=Babe, age=2, weight=1.5, ids=[1, 2])", a.toString());
            assertEquals(a, b, "a transient field is not compared");
            assertEquals(a.hashCode(), b.hashCode());
            assertNotEquals(a, c);
            assertNotEquals(a, null);
            assertNotEquals(a, "Babe");
        }
    }

    @Test
    void dataAndValueHaveToStringEqualsAndHashCode() throws Exception {
        java("Sheep", "@Data public class Sheep { private final String name; private int wool; }");
        java("Lamb", "@Value public class Lamb { String name; int age; }");
        try (URLClassLoader loader = build()) {
            final Class<?> sheep = loader.loadClass("app.Sheep");
            final Object s1 = sheep.getConstructor(String.class).newInstance("Dolly");
            final Object s2 = sheep.getConstructor(String.class).newInstance("Dolly");
            assertEquals("Sheep(name=Dolly, wool=0)", s1.toString());
            assertEquals(s1, s2);
            sheep.getMethod("setWool", int.class).invoke(s2, 3);
            assertNotEquals(s1, s2);
            final Class<?> lamb = loader.loadClass("app.Lamb");
            assertEquals("Lamb(name=Shaun, age=1)", lamb.getConstructor(String.class, int.class).newInstance("Shaun", 1).toString());
        }
    }

    @Test
    void aToStringThatTheClassHasItselfIsNotReplaced() throws Exception {
        java("Duck", "@ToString @EqualsAndHashCode public class Duck { String name = \"d\"; public String toString() { return \"mine\"; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> duck = loader.loadClass("app.Duck");
            final Object d = duck.getConstructor().newInstance();
            assertEquals("mine", d.toString());
            assertEquals(d, duck.getConstructor().newInstance());
        }
    }

    @Test
    void builderHasAMethodForEachFieldAndABuildMethod() throws Exception {
        java("Horse", "@Builder @Getter public class Horse { private final String name; private final int speed; private final List<String> tags; private final String[] marks; private final int legs = 4; }");
        try (URLClassLoader loader = build()) {
            final Class<?> horse = loader.loadClass("app.Horse");
            final Object builder = horse.getMethod("builder").invoke(null);
            final Class<?> builderClass = loader.loadClass("app.Horse$HorseBuilder");
            assertEquals(builderClass, builder.getClass());
            builderClass.getMethod("name", String.class).invoke(builder, "Silver");
            builderClass.getMethod("speed", int.class).invoke(builder, 50);
            builderClass.getMethod("tags", List.class).invoke(builder, List.of("fast"));
            builderClass.getMethod("marks", String[].class).invoke(builder, (Object) new String[]{"star"});
            final Object h = builderClass.getMethod("build").invoke(builder);
            assertEquals("Silver", horse.getMethod("getName").invoke(h));
            assertEquals(50, horse.getMethod("getSpeed").invoke(h));
            assertEquals(List.of("fast"), horse.getMethod("getTags").invoke(h));
            assertEquals(4, horse.getMethod("getLegs").invoke(h));
            assertThrows(NoSuchMethodException.class, () -> builderClass.getMethod("legs", int.class));
        }
    }

    @Test
    void builderWithAnAllArgsConstructorAndAChainedCall() throws Exception {
        java("Mule", "@Builder @AllArgsConstructor @ToString public class Mule { String name; int age; }");
        try (URLClassLoader loader = build()) {
            final Class<?> mule = loader.loadClass("app.Mule");
            final Class<?> builderClass = loader.loadClass("app.Mule$MuleBuilder");
            Object b = mule.getMethod("builder").invoke(null);
            b = builderClass.getMethod("name", String.class).invoke(b, "Molly");
            b = builderClass.getMethod("age", int.class).invoke(b, 9);
            assertEquals("Mule(name=Molly, age=9)", builderClass.getMethod("build").invoke(b).toString());
            assertEquals(1, mule.getDeclaredConstructors().length);
        }
    }

    @Test
    void instanceInitializersRunInAGeneratedConstructor() throws Exception {
        java("Bee", "@AllArgsConstructor @Getter public class Bee { private String name; private int hive; private final List<String> log = new ArrayList<>(); { log.add(\"init\"); hive = hive + 100; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> bee = loader.loadClass("app.Bee");
            final Object b = bee.getConstructor(String.class, int.class).newInstance("Maya", 1);
            assertEquals(List.of("init"), bee.getMethod("getLog").invoke(b));
            assertEquals(1, bee.getMethod("getHive").invoke(b), "the block runs before the assignments of the constructor");
        }
    }

    @Test
    void nonNullParametersAreChecked() throws Exception {
        java("Kiwi", "public class Kiwi { private final String name; public Kiwi(@NonNull String name) { this.name = name; } public String shout(@NonNull String word, int times) { return word + times; } public String getName() { return name; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> kiwi = loader.loadClass("app.Kiwi");
            final var e = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> kiwi.getConstructor(String.class).newInstance((Object) null));
            assertEquals("name is marked non-null but is null", e.getCause().getMessage());
            final Object k = kiwi.getConstructor(String.class).newInstance("Kiki");
            assertEquals("hi2", kiwi.getMethod("shout", String.class, int.class).invoke(k, "hi", 2));
            assertThrows(java.lang.reflect.InvocationTargetException.class, () -> kiwi.getMethod("shout", String.class, int.class).invoke(k, null, 2));
        }
    }

    @Test
    void sneakyThrowsThrowsACheckedExceptionWithoutDeclaringIt() throws Exception {
        java("Owl2", "public class Owl2 { @SneakyThrows public String read(boolean fail) { if (fail) { throw new java.io.IOException(\"disk\"); } return \"ok\"; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> owl = loader.loadClass("app.Owl2");
            final Object o = owl.getConstructor().newInstance();
            assertEquals("ok", owl.getMethod("read", boolean.class).invoke(o, false));
            final var e = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> owl.getMethod("read", boolean.class).invoke(o, true));
            assertInstanceOf(java.io.IOException.class, e.getCause());
            assertEquals(0, owl.getMethod("read", boolean.class).getExceptionTypes().length);
        }
    }

    @Test
    void utilityClassIsFinalWithStaticMembersAndAPrivateConstructor() throws Exception {
        java("Tools", "@UtilityClass public class Tools { int base = 10; public int twice(int x) { return x * 2 + base - 10; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> tools = loader.loadClass("app.Tools");
            assertTrue(Modifier.isFinal(tools.getModifiers()));
            assertTrue(Modifier.isStatic(tools.getMethod("twice", int.class).getModifiers()));
            assertEquals(8, tools.getMethod("twice", int.class).invoke(null, 4));
            assertEquals(1, tools.getDeclaredConstructors().length);
            assertTrue(Modifier.isPrivate(tools.getDeclaredConstructors()[0].getModifiers()));
        }
    }

    @Test
    void valueMakesTheClassFinalAndTheFieldsPrivateFinalAndFieldDefaultsDoesWhatItSays() throws Exception {
        java("Coin", "@Value public class Coin { int cents; }");
        java("Note", "@FieldDefaults(level = AccessLevel.PRIVATE, makeFinal = true) @AllArgsConstructor public class Note { int amount; public static int x; }");
        try (URLClassLoader loader = build()) {
            final Class<?> coin = loader.loadClass("app.Coin");
            assertTrue(Modifier.isFinal(coin.getModifiers()));
            assertEquals(Modifier.PRIVATE | Modifier.FINAL, coin.getDeclaredField("cents").getModifiers());
            final Class<?> note = loader.loadClass("app.Note");
            assertEquals(Modifier.PRIVATE | Modifier.FINAL, note.getDeclaredField("amount").getModifiers());
            assertEquals(Modifier.PUBLIC | Modifier.STATIC, note.getDeclaredField("x").getModifiers());
        }
    }

    @Test
    void accessorsFluentChainAndPrefix() throws Exception {
        java("Frog", "@Getter @Setter @lombok.experimental.Accessors(fluent = true) public class Frog { private String name; private int legs; }");
        java("Toad", "@Getter @Setter @lombok.experimental.Accessors(chain = true) public class Toad { private String name; private int warts; }");
        java("Newt", "@Getter @Setter @lombok.experimental.Accessors(prefix = {\"m\", \"f_\"}) public class Newt { private String mName; private int f_size; private int other; }");
        try (URLClassLoader loader = build()) {
            final Class<?> frog = loader.loadClass("app.Frog");
            final Object f = frog.getConstructor().newInstance();
            assertSame(f, frog.getMethod("name", String.class).invoke(f, "Kermit"), "fluent is chained");
            assertEquals("Kermit", frog.getMethod("name").invoke(f));
            assertThrows(NoSuchMethodException.class, () -> frog.getMethod("getName"));

            final Class<?> toad = loader.loadClass("app.Toad");
            final Object t = toad.getConstructor().newInstance();
            assertSame(t, toad.getMethod("setName", String.class).invoke(t, "Tad"));
            assertEquals("Tad", toad.getMethod("getName").invoke(t));

            final Class<?> newt = loader.loadClass("app.Newt");
            final Object n = newt.getConstructor().newInstance();
            newt.getMethod("setName", String.class).invoke(n, "Nick");
            newt.getMethod("setSize", int.class).invoke(n, 3);
            assertEquals("Nick", newt.getMethod("getName").invoke(n));
            assertEquals(3, newt.getMethod("getSize").invoke(n));
            assertThrows(NoSuchMethodException.class, () -> newt.getMethod("getOther"), "no prefix: no accessor");
        }
    }

    @Test
    void builderOptionsDefaultSingularAndToBuilder() throws Exception {
        java("Cow", "@Builder(builderClassName = \"CowMaker\", builderMethodName = \"maker\", buildMethodName = \"make\", setterPrefix = \"with\", toBuilder = true) @Getter public class Cow { private final String name; @Builder.Default private final int legs = 4; @Singular private final List<String> tags; @Singular(\"mark\") private final Map<String, Integer> marks; @Singular private final Set<String> friends; }");
        try (URLClassLoader loader = build()) {
            final Class<?> cow = loader.loadClass("app.Cow");
            final Class<?> maker = loader.loadClass("app.Cow$CowMaker");
            Object b = cow.getMethod("maker").invoke(null);
            b = maker.getMethod("withName", String.class).invoke(b, "Bessie");
            b = maker.getMethod("withTag", String.class).invoke(b, "a");
            b = maker.getMethod("withTag", String.class).invoke(b, "b");
            b = maker.getMethod("withMark", String.class, Integer.class).invoke(b, "x", 1);
            final Object c = maker.getMethod("make").invoke(b);
            assertEquals("Bessie", cow.getMethod("getName").invoke(c));
            assertEquals(4, cow.getMethod("getLegs").invoke(c), "the default");
            assertEquals(List.of("a", "b"), cow.getMethod("getTags").invoke(c));
            assertEquals(Map.of("x", 1), cow.getMethod("getMarks").invoke(c));
            assertEquals(Set.of(), cow.getMethod("getFriends").invoke(c));
            assertThrows(UnsupportedOperationException.class, () -> ((List<String>) cow.getMethod("getTags").invoke(c)).add("c"));
            final Object again = maker.getMethod("withLegs", int.class).invoke(cow.getMethod("toBuilder").invoke(c), 3);
            final Object d = maker.getMethod("make").invoke(again);
            assertEquals(3, cow.getMethod("getLegs").invoke(d));
            assertEquals("Bessie", cow.getMethod("getName").invoke(d));
            assertEquals(List.of("a", "b"), cow.getMethod("getTags").invoke(d));
        }
    }

    @Test
    void builderOnAConstructorAndOnAStaticMethodAndOnAGenericClass() throws Exception {
        java("Wolf", "@Getter public class Wolf { private final String name; private final int age; @Builder public Wolf(String name, int age) { this.name = name; this.age = age; } }");
        java("Fox", "public class Fox { @Builder public static String describe(String colour, int tails) { return colour + tails; } }");
        java("Box", "@Builder @Getter public class Box<T> { private final T content; private final int size; }");
        try (URLClassLoader loader = build()) {
            final Class<?> wolf = loader.loadClass("app.Wolf");
            final Class<?> wolfBuilder = loader.loadClass("app.Wolf$WolfBuilder");
            Object b = wolf.getMethod("builder").invoke(null);
            wolfBuilder.getMethod("name", String.class).invoke(b, "Akela");
            wolfBuilder.getMethod("age", int.class).invoke(b, 5);
            assertEquals("Akela", wolf.getMethod("getName").invoke(wolfBuilder.getMethod("build").invoke(b)));

            final Class<?> fox = loader.loadClass("app.Fox");
            final Class<?> foxBuilder = loader.loadClass("app.Fox$StringBuilder");
            final Object f = fox.getMethod("builder").invoke(null);
            foxBuilder.getMethod("colour", String.class).invoke(f, "red");
            foxBuilder.getMethod("tails", int.class).invoke(f, 1);
            assertEquals("red1", foxBuilder.getMethod("build").invoke(f));

            final Class<?> box = loader.loadClass("app.Box");
            final Class<?> boxBuilder = loader.loadClass("app.Box$BoxBuilder");
            final Object x = box.getMethod("builder").invoke(null);
            boxBuilder.getMethod("content", Object.class).invoke(x, "stuff");
            boxBuilder.getMethod("size", int.class).invoke(x, 2);
            assertEquals("stuff", box.getMethod("getContent").invoke(boxBuilder.getMethod("build").invoke(x)));
        }
    }

    @Test
    void toStringAndEqualsOptions() throws Exception {
        java("Base1", "@ToString @EqualsAndHashCode @AllArgsConstructor public class Base1 { String id; }");
        java("Hare", "@ToString(callSuper = true, exclude = \"secret\") @EqualsAndHashCode(callSuper = true, of = {\"name\", \"age\"}) public class Hare extends Base1 { String name; int age; String secret; String ignored; public Hare(String id, String name, int age, String secret) { super(id); this.name = name; this.age = age; this.secret = secret; } }");
        java("Mole", "@ToString(onlyExplicitlyIncluded = true, includeFieldNames = false) @EqualsAndHashCode(onlyExplicitlyIncluded = true) public class Mole { @ToString.Include @EqualsAndHashCode.Include String name; @ToString.Exclude String other; public Mole(String name, String other) { this.name = name; this.other = other; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> hare = loader.loadClass("app.Hare");
            final var ctor = hare.getConstructor(String.class, String.class, int.class, String.class);
            final Object h1 = ctor.newInstance("i", "Harry", 3, "s1");
            final Object h2 = ctor.newInstance("i", "Harry", 3, "s2");
            assertEquals("Hare(super=Base1(id=i), name=Harry, age=3, ignored=null)", h1.toString());
            assertEquals(h1, h2);
            assertNotEquals(h1, ctor.newInstance("other", "Harry", 3, "s1"), "callSuper");
            final Class<?> mole = loader.loadClass("app.Mole");
            final var mctor = mole.getConstructor(String.class, String.class);
            assertEquals("Mole(Moley)", mctor.newInstance("Moley", "x").toString());
            assertEquals(mctor.newInstance("Moley", "x"), mctor.newInstance("Moley", "y"));
        }
    }

    @Test
    void constructorOptionsAccessStaticNameAndForce() throws Exception {
        java("Crab", "@AllArgsConstructor(staticName = \"of\") @Getter public class Crab { private final String name; private int claws; }");
        java("Seal", "@NoArgsConstructor(force = true, access = AccessLevel.PROTECTED) @Getter public class Seal { private final String name; private final int age; private final boolean wet; }");
        java("Eel", "@RequiredArgsConstructor @Getter public class Eel { @NonNull private String name; private int length; }");
        try (URLClassLoader loader = build()) {
            final Class<?> crab = loader.loadClass("app.Crab");
            assertTrue(Modifier.isPrivate(crab.getDeclaredConstructor(String.class, int.class).getModifiers()));
            final Object c = crab.getMethod("of", String.class, int.class).invoke(null, "Sebastian", 2);
            assertEquals(2, crab.getMethod("getClaws").invoke(c));
            final Class<?> seal = loader.loadClass("app.Seal");
            final var ctor = seal.getDeclaredConstructor();
            assertTrue(Modifier.isProtected(ctor.getModifiers()));
            ctor.setAccessible(true);
            final Object s = ctor.newInstance();
            assertNull(seal.getMethod("getName").invoke(s));
            assertEquals(0, seal.getMethod("getAge").invoke(s));
            assertEquals(false, seal.getMethod("isWet").invoke(s));
            final Class<?> eel = loader.loadClass("app.Eel");
            final Object e = eel.getConstructor(String.class).newInstance("Sparky");
            assertEquals("Sparky", eel.getMethod("getName").invoke(e));
            assertThrows(java.lang.reflect.InvocationTargetException.class, () -> eel.getConstructor(String.class).newInstance((Object) null));
        }
    }

    @Test
    void synchronizedCleanupValAndLazyGetter() throws Exception {
        java("Gate", "public class Gate { int count; @Synchronized public int next() { return ++count; } @Synchronized public static String hello() { return \"hi\"; } }");
        java("Door", "public class Door { public static String use(java.util.List<String> log) throws Exception { @Cleanup java.io.StringReader reader = new java.io.StringReader(\"abc\"); val first = (char) reader.read(); log.add(\"read \" + first); return \"ok\" + first; } }");
        java("Lazy", "public class Lazy { public static int computed; @Getter(lazy = true) private final String value = compute(); static String compute() { computed++; return \"v\"; } }");
        java("PlainError", "@StandardException public class PlainError extends Exception { }");
        try (URLClassLoader loader = build()) {
            final Class<?> gate = loader.loadClass("app.Gate");
            final Object g = gate.getConstructor().newInstance();
            assertEquals(1, gate.getMethod("next").invoke(g));
            assertEquals(2, gate.getMethod("next").invoke(g));
            assertEquals("hi", gate.getMethod("hello").invoke(null));
            assertTrue(gate.getDeclaredField("$lock") != null && gate.getDeclaredField("$LOCK") != null);

            final Class<?> door = loader.loadClass("app.Door");
            final var log = new java.util.ArrayList<String>();
            assertEquals("oka", door.getMethod("use", List.class).invoke(null, log));
            assertEquals(List.of("read a"), log);

            final Class<?> lazy = loader.loadClass("app.Lazy");
            final Object l = lazy.getConstructor().newInstance();
            assertEquals(0, lazy.getDeclaredField("computed").getInt(null));
            assertEquals("v", lazy.getMethod("getValue").invoke(l));
            assertEquals("v", lazy.getMethod("getValue").invoke(l));
            assertEquals(1, lazy.getDeclaredField("computed").getInt(null), "computed once");

            final Class<?> error = loader.loadClass("app.PlainError");
            assertEquals("boom", ((Exception) error.getConstructor(String.class).newInstance("boom")).getMessage());
            assertEquals(4, error.getConstructors().length);
        }
    }

    @Test
    void floggerUsesTheFactoryWithoutArguments() throws Exception {
        java("Dove", "@lombok.extern.flogger.Flogger public class Dove { public String who() { return log.hello(); } }");
        try (URLClassLoader loader = build()) {
            final Class<?> dove = loader.loadClass("app.Dove");
            assertEquals("flogger", dove.getMethod("who").invoke(dove.getConstructor().newInstance()));
        }
    }

    @Test
    void lockedAndValInNestedStatements() throws Exception {
        java("Vault", "public class Vault { int n; @Locked public int bump() { return ++n; } @Locked public static String s() { return \"static\"; } }");
        java("Silo", "public class Silo { int n; @Locked.Read public int peek() { return n; } @Locked.Write public void set(int v) { n = v; } }");
        java("Looper", "public class Looper { public static int sum(java.util.List<Integer> items) { int total = 0; for (val item : items) { val doubled = item * 2; if (doubled > 0) { val plus = doubled + 1; total += plus; } } return total; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> vault = loader.loadClass("app.Vault");
            final Object v = vault.getConstructor().newInstance();
            assertEquals(1, vault.getMethod("bump").invoke(v));
            final Class<?> silo = loader.loadClass("app.Silo");
            final Object sv = silo.getConstructor().newInstance();
            silo.getMethod("set", int.class).invoke(sv, 7);
            assertEquals(7, silo.getMethod("peek").invoke(sv));
            assertEquals("static", vault.getMethod("s").invoke(null));
            assertTrue(vault.getDeclaredField("$lock") != null && vault.getDeclaredField("$LOCK") != null);
            assertEquals(15, loader.loadClass("app.Looper").getMethod("sum", List.class).invoke(null, List.of(1, 2, 3)));
        }
    }

    @Test
    void lombokConfigAccessorsLoggerNoIsPrefixNonNullAndCustomLog() throws Exception {
        Files.writeString(ws.resolve("lombok.config"), String.join(System.lineSeparator(),
                "# project wide",
                "lombok.accessors.fluent = true",
                "lombok.log.fieldName = LOGGER",
                "lombok.log.custom.declaration = org.slf4j.Logger org.slf4j.LoggerFactory.getLogger(TYPE)",
                "lombok.nonNull.exceptionType = IllegalArgumentException",
                "lombok.getter.noIsPrefix = true",
                "lombok.fieldDefaults.defaultPrivate = true"));
        java("Panda", "@Getter @Setter @CustomLog public class Panda { String name; boolean cute; public String who() { return LOGGER.getName(); } public void eat(@NonNull String food) { } }");
        try (URLClassLoader loader = build()) {
            final Class<?> panda = loader.loadClass("app.Panda");
            final Object p = panda.getConstructor().newInstance();
            panda.getMethod("name", String.class).invoke(p, "Po");
            assertEquals("Po", panda.getMethod("name").invoke(p));
            panda.getMethod("cute", boolean.class).invoke(p, true);
            assertEquals(true, panda.getMethod("cute").invoke(p));
            assertEquals("app.Panda", panda.getMethod("who").invoke(p));
            assertTrue(Modifier.isPrivate(panda.getDeclaredField("name").getModifiers()), "defaultPrivate");
            final var e = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> panda.getMethod("eat", String.class).invoke(p, new Object[]{null}));
            assertInstanceOf(IllegalArgumentException.class, e.getCause());
        }
    }

    @Test
    void tolerateLetsLombokGenerateNextToAMethodOfTheSameName() throws Exception {
        java("Quokka", "@Setter public class Quokka { String name; @lombok.experimental.Tolerate public void setName(int n) { name = \"n\" + n; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> quokka = loader.loadClass("app.Quokka");
            final Object q = quokka.getConstructor().newInstance();
            quokka.getMethod("setName", String.class).invoke(q, "x");
            final var nameField = quokka.getDeclaredField("name"); nameField.setAccessible(true);
            assertEquals("x", nameField.get(q));
            quokka.getMethod("setName", int.class).invoke(q, 2);
            assertEquals("n2", nameField.get(q));
        }
    }

    @Test
    void withByTransformsOneField() throws Exception {
        java("Pt", "@lombok.experimental.WithBy @AllArgsConstructor @Getter public class Pt { private final int x; private final String label; private final boolean on; }");
        try (URLClassLoader loader = build()) {
            final Class<?> pt = loader.loadClass("app.Pt");
            final Object p = pt.getConstructor(int.class, String.class, boolean.class).newInstance(1, "a", true);
            final Object q = pt.getMethod("withXBy", java.util.function.IntUnaryOperator.class).invoke(p, (java.util.function.IntUnaryOperator) v -> v + 5);
            assertEquals(6, pt.getMethod("getX").invoke(q));
            assertEquals("a", pt.getMethod("getLabel").invoke(q));
            final Object r = pt.getMethod("withLabelBy", java.util.function.Function.class).invoke(p, (java.util.function.Function<String, String>) v -> v + "!");
            assertEquals("a!", pt.getMethod("getLabel").invoke(r));
            assertEquals(true, pt.getMethod("isOn").invoke(r));
        }
    }

    @Test
    void obtainViaGivesToBuilderAnotherSource() throws Exception {
        java("Scoop", "@Builder(toBuilder = true) @Getter public class Scoop { private final String name; @Builder.ObtainVia(method = \"shout\") private final String loud; String shout() { return loud + \"!\"; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> scoop = loader.loadClass("app.Scoop");
            Object b = scoop.getMethod("builder").invoke(null);
            final Class<?> builderClass = loader.loadClass("app.Scoop$ScoopBuilder");
            b = builderClass.getMethod("name", String.class).invoke(b, "n");
            b = builderClass.getMethod("loud", String.class).invoke(b, "hey");
            final Object first = builderClass.getMethod("build").invoke(b);
            final Object copy = builderClass.getMethod("build").invoke(scoop.getMethod("toBuilder").invoke(first));
            assertEquals("hey!", scoop.getMethod("getLoud").invoke(copy));
        }
    }

    @Test
    void lombokVarIsALocalVariable() throws Exception {
        java("Vary", "public class Vary { public static int f() { var x = 1; x += 2; return x; } }");
        try (URLClassLoader loader = build()) {
            assertEquals(3, loader.loadClass("app.Vary").getMethod("f").invoke(null));
        }
    }

    @Test
    void fieldNameConstantsAsClassAndAsEnum() throws Exception {
        java("Cols", "@FieldNameConstants public class Cols { String first; int second; static int skip; @FieldNameConstants.Exclude String hidden; }");
        java("Kinds", "@FieldNameConstants(asEnum = true, innerTypeName = \"K\") public class Kinds { String one; int two; }");
        try (URLClassLoader loader = build()) {
            final Class<?> fields = loader.loadClass("app.Cols$Fields");
            assertEquals("first", fields.getField("first").get(null));
            assertEquals("second", fields.getField("second").get(null));
            assertThrows(NoSuchFieldException.class, () -> fields.getField("hidden"));
            assertThrows(NoSuchFieldException.class, () -> fields.getField("skip"));
            final Class<?> kinds = loader.loadClass("app.Kinds$K");
            assertEquals(2, kinds.getEnumConstants().length);
        }
    }

    @Test
    void lombokConfigOnlyExplicitlyIncludedAndBuilderClassName() throws Exception {
        Files.writeString(ws.resolve("lombok.config"), String.join(System.lineSeparator(),
                "lombok.toString.onlyExplicitlyIncluded = true",
                "lombok.builder.className = Make*"));
        java("Cat", "@ToString @Builder public class Cat { @ToString.Include String name; String secret; }");
        try (URLClassLoader loader = build()) {
            final Class<?> cat = loader.loadClass("app.Cat");
            final Class<?> make = loader.loadClass("app.Cat$MakeCat");
            Object b = cat.getMethod("builder").invoke(null);
            b = make.getMethod("name", String.class).invoke(b, "Tom");
            b = make.getMethod("secret", String.class).invoke(b, "x");
            final String text = make.getMethod("build").invoke(b).toString();
            assertTrue(text.contains("Tom") && !text.contains("x)") && !text.contains("secret"), text);
        }
    }

    @Test
    void lombokConfigFieldNameConstants() throws Exception {
        Files.writeString(ws.resolve("lombok.config"), String.join(System.lineSeparator(),
                "lombok.fieldNameConstants.uppercase = true",
                "lombok.fieldNameConstants.prefix = F_",
                "lombok.fieldNameConstants.suffix = _X",
                "lombok.fieldNameConstants.innerTypeName = Names"));
        java("Cfg", "@FieldNameConstants public class Cfg { String firstName; int age; }");
        try (URLClassLoader loader = build()) {
            final Class<?> names = loader.loadClass("app.Cfg$Names");
            assertEquals("firstName", names.getField("F_FIRST_NAME_X").get(null));
            assertEquals("age", names.getField("F_AGE_X").get(null));
        }
    }

    @Test
    void onMethodOnConstructorAndOnParam() throws Exception {
        java("Lynx", "@AllArgsConstructor(onConstructor_ = @Deprecated) public class Lynx { @Getter(onMethod_ = {@Deprecated}) @Setter(onParam_ = @Deprecated) private String name; }");
        try (URLClassLoader loader = build()) {
            final Class<?> lynx = loader.loadClass("app.Lynx");
            assertTrue(lynx.getDeclaredConstructor(String.class).isAnnotationPresent(Deprecated.class));
            assertTrue(lynx.getMethod("getName").isAnnotationPresent(Deprecated.class));
            assertFalse(lynx.getMethod("setName", String.class).isAnnotationPresent(Deprecated.class));
            assertTrue(lynx.getMethod("setName", String.class).getParameters()[0].isAnnotationPresent(Deprecated.class));
        }
    }

    @Test
    void extensionMethods() throws Exception {
        java("Strings2", "public class Strings2 { public static String shout(String s) { return s.toUpperCase() + \"!\"; } public static int twice(int n) { return n * 2; } public static String glue(String a, String b) { return a + b; } }");
        java("Speaker", "@lombok.experimental.ExtensionMethod(Strings2.class) public class Speaker { public String run(String s) { return s.shout(); } public String both(String a) { return a.glue(\"-\").shout(); } public int length(String s) { return s.length(); } public String joined(String a) { return a.glue(\"-\"); } public String twiceShout(String a) { return a.shout().shout(); } }");
        try (URLClassLoader loader = build()) {
            final Class<?> speaker = loader.loadClass("app.Speaker");
            final Object o = speaker.getConstructor().newInstance();
            assertEquals("HI!", speaker.getMethod("run", String.class).invoke(o, "hi"));
            assertEquals("A-!", speaker.getMethod("both", String.class).invoke(o, "a"));
            assertEquals(2, speaker.getMethod("length", String.class).invoke(o, "ab"), "a real method still wins");
            assertEquals("a-", speaker.getMethod("joined", String.class).invoke(o, "a"));
            assertEquals("HI!!", speaker.getMethod("twiceShout", String.class).invoke(o, "hi"));
        }
    }

    @Test
    void extensionMethodsSuppressTheBaseMethodsUnlessToldNot() throws Exception {
        java("Strings3", "public class Strings3 { public static String trim(String s) { return \"T:\" + s; } }");
        java("Wins", "@lombok.experimental.ExtensionMethod(Strings3.class) public class Wins { public String run(String s) { return s.trim(); } }");
        java("Loses", "@lombok.experimental.ExtensionMethod(value = Strings3.class, suppressBaseMethods = false) public class Loses { public String run(String s) { return s.trim(); } }");
        try (URLClassLoader loader = build()) {
            assertEquals("T: x ", loader.loadClass("app.Wins").getMethod("run", String.class)
                    .invoke(loader.loadClass("app.Wins").getConstructor().newInstance(), " x "));
            assertEquals("x", loader.loadClass("app.Loses").getMethod("run", String.class)
                    .invoke(loader.loadClass("app.Loses").getConstructor().newInstance(), " x "));
        }
    }

    @Test
    void delegateForwardsAMethodWithTypeParameters() throws Exception {
        java("Shelf", "public class Shelf { @lombok.experimental.Delegate private final List<String> items = new ArrayList<>(List.of(\"a\", \"b\")); }");
        try (URLClassLoader loader = build()) {
            final Class<?> shelf = loader.loadClass("app.Shelf");
            final Object o = shelf.getConstructor().newInstance();
            final Object[] out = (Object[]) shelf.getMethod("toArray", Object[].class).invoke(o, (Object) new String[0]);
            assertEquals(2, out.length);
            assertEquals("b", out[1]);
        }
    }

    @Test
    void delegateForwardsTheMethodsOfAField() throws Exception {
        java("Playlist", "public class Playlist { @lombok.experimental.Delegate private final List<String> songs = new ArrayList<>(); public int count() { return size(); } }");
        java("Named", "public class Named { @lombok.experimental.Delegate(types = CharSequence.class) private final String text; public Named(String text) { this.text = text; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> playlist = loader.loadClass("app.Playlist");
            final Object p = playlist.getConstructor().newInstance();
            assertEquals(true, playlist.getMethod("add", String.class).invoke(p, "song"));
            assertEquals("song", playlist.getMethod("get", int.class).invoke(p, 0));
            assertEquals(1, playlist.getMethod("count").invoke(p));
            assertEquals(false, playlist.getMethod("isEmpty").invoke(p));
            final Class<?> named = loader.loadClass("app.Named");
            final Object n = named.getConstructor(String.class).newInstance("hello");
            assertEquals(5, named.getMethod("length").invoke(n));
            assertEquals('e', named.getMethod("charAt", int.class).invoke(n, 1));
            assertThrows(NoSuchMethodException.class, () -> named.getMethod("trim"), "types limits the methods");
        }
    }

    @Test
    void superBuilderToBuilderCopiesTheValuesOfTheClassAndItsSuperclass() throws Exception {
        java("Animal", "@SuperBuilder(toBuilder = true) @Getter public class Animal { private final String name; @Singular private final java.util.List<String> tags; }");
        java("Dog", "@SuperBuilder(toBuilder = true) @Getter public class Dog extends Animal { private final int age; }");
        try (URLClassLoader loader = build()) {
            final Class<?> dog = loader.loadClass("app.Dog");
            Object b = dog.getMethod("builder").invoke(null);
            b = loader.loadClass("app.Dog$DogBuilder").getMethod("age", int.class).invoke(b, 4);
            b = loader.loadClass("app.Animal$AnimalBuilder").getMethod("name", String.class).invoke(b, "Rex");
            b = loader.loadClass("app.Animal$AnimalBuilder").getMethod("tag", String.class).invoke(b, "good");
            final Object first = loader.loadClass("app.Dog$DogBuilder").getMethod("build").invoke(b);
            final Object builder = dog.getMethod("toBuilder").invoke(first);
            b = loader.loadClass("app.Animal$AnimalBuilder").getMethod("name", String.class).invoke(builder, "Max");
            final Object second = loader.loadClass("app.Dog$DogBuilder").getMethod("build").invoke(b);
            assertEquals("Max", loader.loadClass("app.Animal").getMethod("getName").invoke(second));
            assertEquals(4, dog.getMethod("getAge").invoke(second));
            assertEquals(java.util.List.of("good"), loader.loadClass("app.Animal").getMethod("getTags").invoke(second));
            assertEquals("Rex", loader.loadClass("app.Animal").getMethod("getName").invoke(first));
        }
    }

    @Test
    void builderOnARecordUsesTheComponents() throws Exception {
        java("Point", "@Builder(toBuilder = true) public record Point(int x, String label, @Singular java.util.List<String> notes) { }");
        try (URLClassLoader loader = build()) {
            final Class<?> point = loader.loadClass("app.Point");
            final Class<?> builderClass = loader.loadClass("app.Point$PointBuilder");
            Object b = point.getMethod("builder").invoke(null);
            b = builderClass.getMethod("x", int.class).invoke(b, 3);
            b = builderClass.getMethod("label", String.class).invoke(b, "p");
            b = builderClass.getMethod("note", String.class).invoke(b, "n1");
            final Object built = builderClass.getMethod("build").invoke(b);
            assertEquals(3, point.getMethod("x").invoke(built));
            assertEquals("p", point.getMethod("label").invoke(built));
            assertEquals(java.util.List.of("n1"), point.getMethod("notes").invoke(built));
        }
    }

    @Test
    void builderAccessLevelIsApplied() throws Exception {
        java("Hidden", "@Builder(access = AccessLevel.PRIVATE) public class Hidden { int a; }");
        java("Shy", "@Builder(access = AccessLevel.PACKAGE) public class Shy { int a; void plain() { } }");
        try (URLClassLoader loader = build()) {
            final Class<?> hidden = loader.loadClass("app.Hidden");
            assertTrue(java.lang.reflect.Modifier.isPrivate(hidden.getDeclaredMethod("builder").getModifiers()));
            assertTrue(java.lang.reflect.Modifier.isPrivate(loader.loadClass("app.Hidden$HiddenBuilder").getModifiers()));
            // a method without a modifier of a Java class is package-private
            final Class<?> shy = loader.loadClass("app.Shy");
            final int open = java.lang.reflect.Modifier.PUBLIC | java.lang.reflect.Modifier.PRIVATE | java.lang.reflect.Modifier.PROTECTED;
            assertEquals(0, shy.getDeclaredMethod("plain").getModifiers() & open);
            assertEquals(0, shy.getDeclaredMethod("builder").getModifiers() & open);
            assertEquals(0, loader.loadClass("app.Shy$ShyBuilder").getModifiers() & java.lang.reflect.Modifier.PUBLIC);
        }
    }

    @Test
    void superBuilderBuildsAClassAndItsSubclass() throws Exception {
        java("Vehicle", "@SuperBuilder @Getter public class Vehicle { private final String name; @Builder.Default private final int wheels = 4; }");
        java("Truck", "@SuperBuilder @Getter public class Truck extends Vehicle { private final int load; }");
        try (URLClassLoader loader = build()) {
            final Class<?> vehicle = loader.loadClass("app.Vehicle");
            final Class<?> truck = loader.loadClass("app.Truck");
            final Class<?> truckBuilder = loader.loadClass("app.Truck$TruckBuilder");
            Object b = truck.getMethod("builder").invoke(null);
            b = truckBuilder.getMethod("load", int.class).invoke(b, 9);
            b = loader.loadClass("app.Vehicle$VehicleBuilder").getMethod("name", String.class).invoke(b, "Big");
            final Object t = truckBuilder.getMethod("build").invoke(b);
            assertEquals(9, truck.getMethod("getLoad").invoke(t));
            assertEquals("Big", vehicle.getMethod("getName").invoke(t));
            assertEquals(4, vehicle.getMethod("getWheels").invoke(t), "the default of the superclass");
            assertInstanceOf(truck, t);
        }
    }

    @Test
    void aClassThatExtendsAGenericClassWithItselfAsTypeArgument() throws Exception {
        java("Crtp", "public class Crtp { public static abstract class Base<A extends CharSequence, B extends Base<A, B>> { public abstract B self(); } public static final class Impl extends Base<String, Impl> { public Impl self() { return this; } } public static Base<?, ?> make() { return new Impl(); } }");
        try (URLClassLoader loader = build()) {
            final Class<?> impl = loader.loadClass("app.Crtp$Impl");
            assertEquals("app.Crtp$Base", impl.getSuperclass().getName());
            final Class<?> crtp = loader.loadClass("app.Crtp");
            assertNotNull(crtp.getMethod("make").invoke(null));
        }
    }

    @Test
    void helperMakesTheMethodsOfALocalClassCallable() throws Exception {
        java("Chef", "public class Chef { public static String cook(int base) { final int bonus = 0; @Helper class Helpers { int add(int a) { return a + 3 + base - base + bonus; } String twice(String s) { return s + s; } } return twice(\"x\") + add(base) + add(1); } }");
        try (URLClassLoader loader = build()) {
            assertEquals("xx104", loader.loadClass("app.Chef").getMethod("cook", int.class).invoke(null, 7) + "");
        }
    }

    @Test
    void aGetterThatTheClassHasItselfIsNotReplaced() throws Exception {
        java("Owl", "@Getter public class Owl { private String name = \"n\"; public String getName() { return \"mine\"; } }");
        try (URLClassLoader loader = build()) {
            final Class<?> owl = loader.loadClass("app.Owl");
            assertEquals("mine", owl.getMethod("getName").invoke(owl.getConstructor().newInstance()));
        }
    }
}
