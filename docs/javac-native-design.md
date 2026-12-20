# javac in a native executable

Status: steps 1 to 3 and test runners done (issue #74). Measured 2026-12-20.

## Summary

- **javac itself can be built with `nabu-native-image` and it works** for a first small case: a native executable that
  compiles a Java file and writes a class file identical to that of javac on a JVM.
- What is missing is mostly around it: finding the classes of the JDK, a few natives, and loading annotation
  processors.
- Proposal: first make plain `javac` work (steps 1 and 2). Put annotation processors into the executable at build time
  (step 3). Do not try to load them at run time.

## The experiment

A small program calls javac through `JavacTool.create()`. Built on Windows with `-O0`:

| | |
|---|---|
| Build time | 23 s |
| Executable | 34 MB |
| Reached | 3892 classes, 27897 methods |
| JDK functions without implementation that are called somewhere | 1057 (371 classes) |

Compiling one small file with lambdas and streams, median of 7 runs of the whole process: **416 ms** native, **727 ms**
`javac` of the JDK. The class files are identical byte for byte, and the result runs.

This is one file, and it needed four workarounds in the program:

1. The source and the output were own `JavaFileObject`s, so javac never asked a `Path` for its URI.
2. `JavaFileManager.getClassLoader` returned null.
3. The message bundles of javac were listed in `reflect-config.json` and `resource-config.json`.
4. `-source 8 -target 8 -bootclasspath <java.base classes extracted with jimage>`, and `-proc:none`.

## What failed without them (before step 1)

| Problem | Where it stops | Size |
|---|---|---|
| The message bundles (`com.sun.tools.javac.resources.*`) are only named by a string | `MissingResourceException` at start | small: known list, built into `nabu-native-image` |
| `Unsafe.putChar` has no native | `WindowsPath.toUri`, when a class file is written | small; the next missing native on that path is not known |
| `new URLClassLoader(...)` calls a `ClassLoader` constructor without implementation | javac sets up the plugin and processor class loader, also with `-proc:none` | small for a loader that finds nothing |
| `--system <jdk>` (the default way to find `java.lang`) | the `jrt` file system over `lib/modules`; on Windows it stops at `Unsafe.putChar` | not known |
| `--release N` | `release version N not supported`: javac reads `lib/ct.sym`, which is a zip file. The likely cause is that the zip file system provider is not in the executable; not checked | not known |

## Proposal

**Step 1. javac runs with its normal file manager.** The bundles, `Unsafe.putChar` and what follows it, and a class
loader constructor that works and finds nothing. Done when `nabu-javac Hello.java -bootclasspath ... -source 8` works
without workarounds, with an integration test that compares the class files with those of the JDK.

What step 1 took, found while doing it (`JavacNativeImageIT` compiles with a jar on the class path and compares class
files and diagnostics with the JDK):

- The message bundles, `Unsafe.putChar` and `copySwapMemory0`, `Path.toUri` without natives and the `ClassLoader`
  constructor, as listed above. The ICU normalization data, which `-help` needs through `Collator`.
- Jars: javac reads them with the zip file system. That needed its provider, `Perf.createLong`, a `checkAccess`
  without Windows natives, and `Files` methods that hand paths of another file system to its provider.
- The `Inflater` natives of the runtime lacked their receiver: no native executable could decompress.

Known difference: `-help` prints the options in another order, because `Collator` does not ignore the hyphen.

**Step 2. javac finds the JDK by itself.** `--release` through `ct.sym` and the default `--system`, both reading from an
installed JDK (`JAVA_HOME`). The executable needs a JDK on disk, not a running JVM. Done when
`nabu-javac Hello.java` works and a larger set of sources (for example the modules of this project) gives the same
class files as the JDK.

What step 2 took: javac and the `jrt` file system take the JDK from `JAVA_HOME` (`java.home` of a native executable
is its own directory); `lib/modules` is read through a read-only memory mapping, which the runtime did not have;
`ct.sym` is opened with the zip provider; and the platform provider behind `--release`, which the module `jdk.compiler`
declares, is given to javac directly. With no options, `--release 8`, `17` and `25` the class files are those of the
JDK. The sources of the modules `compiler-api` and `compiler` of this project give the same classes and diagnostics;
with the `-O0` build, `compiler` (370 sources) took 7.2 s native and 6.2 s with the JDK.

Not covered: `--system` with another JDK than `JAVA_HOME`.

**Step 3. Annotation processors, built in.** The processors and compiler plugins are named when the executable is built
and are compiled into it; `ServiceLoader` finds them there. One executable then fits one set of processors.

What step 3 took, and how to use it:

```
nabu-native-image -cp "launcher-classes;processor.jar;library.jar" -o javac Javac
javac -proc:full -cp library.jar Source.java
```

- The processor or plugin and its dependencies go on the class path of the build. `-processorpath` of the native javac
  has no effect. `-processor` and `-Xplugin` choose among the built-in ones.
- When a class-path entry declares a processor or a plugin, the resources of that entry are embedded (templates) and
  every annotation type on the class path gets a proxy class and reflection data, for `Element.getAnnotation`.
- `Trees.instance` finds javac without reflection; the annotations on a processor class (`@SupportedAnnotationTypes`)
  are kept; `super.init` of an inherited `init` links; `Class.forName(Module, String)` no longer binds to
  `forName(String)`, which broke `Collator` and other locale bundles in any native program.
- A processor that uses reflection needs the usual native-image configuration, as any native program. The tracing agent
  of GraalVM writes it: run the launcher on a GraalVM JVM with `-agentlib:native-image-agent=config-output-dir=...`
  and put the result under `META-INF/native-image` on the class path.

Tried (Windows): a test processor and plugin (`JavacNativeImageIT`); picocli-codegen 4.7.7, with one reflection entry
for `picocli.CommandLine$AutoHelpMixin`, generates the output of the JDK; MapStruct 1.6.3, with the agent's
configuration, generates the same classes. Known difference: MapStruct's version comment in the generated source has an
empty version (no jar manifest) and reports Java 17.0.0, the `java.version` of every native program.

**Test runners** need the same as step 3: the tests are compiled into the executable. Loading test classes at run time
is not part of this proposal.

## Test runners (JUnit Platform)

A runner is an ordinary program that uses the JUnit `Launcher`. The test classes, JUnit and the engine go on the class
path of the build:

```
nabu-native-image -cp "test-classes:junit-jars..." -o runtests RunTests
```

- A class path with a test engine makes the compiler register what JUnit reads through reflection: the classes that use
  its annotations (also composed ones) with their superclasses, and the classes those annotations name (extensions,
  argument providers). No `reflect-config.json` is needed for that.
- A native executable has no class path to scan, so `selectPackage` and classpath roots find nothing. The names of the
  top-level test classes are the resource `META-INF/nabu/test-classes`, one per line: read it and use `selectClass`.
- Test classes in the default package are not found: reflection does not list their members.
- Mocking libraries generate classes at run time and do not work.

What it took (`TestRunnerNativeImageIT` compares the output with that of the JVM): `java.util.logging` with the
`Logger` constructor of current JDKs, the serial form JUnit asks for at class initialization,
`Executable.isAccessible`, `Array.get` on primitive arrays, one object per annotation in the metadata, and annotation
array values that contain a comma. The last four were wrong or missing in any native program.

Tried: JUnit 6.1.3 (the test) and 5.12.2, on Windows.

## Not proposed

- **Loading processors at run time through the interpreter.** The interpreter keeps its own object model (#109), so
  only handles cross the bridge. A processor uses the whole `javax.lang.model` API on live javac objects.
- **Running javac in the interpreter.** It starts and gets as far as type checking, then fails with a
  `StackOverflowError`: `Type.hashCode` calls `super.hashCode()` and ends up in itself. That is a bug of the interpreter
  worth fixing on its own. The speed of javac in the interpreter was not measured.

## Open points

- Built with `-O0` only. macOS was not tried. Picocli and MapStruct were only tried on Windows.
- Larger inputs can reach methods without implementation that these did not.
- Peak memory of the native javac was not measured.
