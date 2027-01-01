---
layout: page
title: nabu-native-image
---

`nabu-native-image` compiles a Java program that is already built (a jar, or a directory of classes) to a native executable with the [LLVM backend]({{ site.baseurl }}/backends/llvm/). It is used like GraalVM's `native-image`:

```
nabu-native-image [options] class [imagename]
nabu-native-image [options] -jar jarfile [imagename]
```

```
nabu-native-image -cp app.jar:lib/* com.acme.Tool        # builds ./tool
nabu-native-image -jar tool.jar -o tool -d build/bin     # Main-Class and Class-Path from the manifest
nabu-native-image --doctor                               # checks gcc/clang, libgc and the runtime
```

The toolchain it needs (gcc or clang, libgc) is described in [Installing the LLVM toolchain]({{ site.baseurl }}/backends/llvm/installation/); if a build or the executable fails, see [LLVM Troubleshooting]({{ site.baseurl }}/backends/llvm/troubleshooting/). Known gaps are in [Known limitations]({{ site.baseurl }}/limitations/).

## Options

| Option | Meaning |
|---|---|
| `-cp`, `--class-path` | jars and directories; `dir/*` adds the jars of `dir` |
| `-jar` | the program is a jar: `Main-Class` and `Class-Path` come from its manifest |
| `-o` | name of the executable (default: the class name in lower case, or the name of the jar) |
| `-d`, `--output-dir` | where the executable is written (default: the current directory) |
| `--gc` | `BOEHM` (default) or `NONE` |
| `-O0` … `-O3`, `-Os`, `-Oz`, `--opt` | `NONE`, `DEFAULT`, `AGGRESSIVE`, `SIZE` or `SIZE_AGGRESSIVE` |
| `-g`, `--debug` | emit full debug info (DWARF) in the executable and the object files. Off by default: smaller output and far less memory while compiling. With it, JDK methods that LLVM inlined become frames of a stack trace too |
| `--fail-on-differences` | fail the build when the differences report has a place (those of the JDK included) |
| `--accept-differences <file>` | the same, but the places of that earlier report are accepted: only new ones fail the build |
| `--strict`, `--no-fallback` | fail the build when the program or its libraries call a method that has no implementation (a `native` method of the program, a library method that could not be compiled) |
| `--static` | link the runtime of the toolchain into the executable. This is the default on Windows: the executable runs without the MinGW `bin` directory on the `PATH` |
| `--dynamic` | do not link it in (Windows): the executable needs the MinGW DLLs, `libwinpthread-1.dll`, on the `PATH` |
| `--pgo <instrument\|file>` | profile-guided optimization. `instrument` builds a program that counts what it does (run it under a workload with `LLVM_PROFILE_FILE=x.profraw` and `NABU_PROFILE_WRITE_EVERY=5`, then `llvm-profdata merge x.profraw -o x.profdata`, version 22); a `.profdata` file builds with that profile. A profile belongs to the compiler version and to the program it was made from |
| `--pgo-train <command>` | the whole cycle in one build: build with counters, run the command, merge, build with the profile. The profile stays next to the executable as `<name>.profdata`: two training runs need not count the same, so keep that file to repeat the build, with `--pgo <name>.profdata`. The command runs the program in `$NABU_PGO_EXE` (`%NABU_PGO_EXE%` on Windows) under a workload and stops it; the counters go to `$LLVM_PROFILE_FILE`. About three times the build time; needs `llvm-profdata` 22 on the `PATH` or in `NABU_LLVM_PROFDATA`. On the petstore: 15-25% more requests per second |
| `--keep-work` | keep the directory with the intermediate files (`.nabu-build-<name>`) |
| `--doctor` | check what a build needs |

Options of `native-image` that have no meaning here (`-H:…`, `-R:…`, `--initialize-at-…`, `-march=…`, …) are accepted and ignored with a warning, so existing command lines keep working.

The `META-INF/native-image` configuration of the jars (reflection, resources, proxies) is read as GraalVM reads it, so the output of the GraalVM tracing agent can be used as is.

## What comes out

- `<name>` (`<name>.exe` on Windows), the executable;
- `lib/tzdb.dat` next to it: the time zone data the program reads at run time, which must stay next to the executable;
- `<name>.differences.txt`: where the executable can fail or behave differently from the JVM, each with a code, what to do instead and who calls it, from the program down (see below).
- `<name>.unresolved.txt`: every function without an implementation, grouped by class. Most are only reached through dispatch and are never executed themselves; the differences report leaves those out.
- `<name>.warnings.txt`: the details of the warnings the build summarizes.

On Windows the runtime of the MinGW toolchain (`libwinpthread`, `libgcc`) is linked into the executable, so it needs no DLLs of the toolchain and does not depend on which copy of `libwinpthread-1.dll` comes first on the `PATH`. With `--dynamic` it does: an older copy of that DLL from another program (Multipass, for example) then makes the executable fail to start with the error `0xC0000139`. On Linux and macOS nothing changes.

## Closed world

The executable contains only what the build can reach from `main`. Three things help it find the rest:

- **Configuration.** Reflection, resources and proxies come from `META-INF/native-image`. To write it for a program, run the program on a JVM with the GraalVM tracing agent (`-agentlib:native-image-agent=config-output-dir=META-INF/native-image`) and put the directory in a jar on the class path. The files are used as they are.
- **ServiceLoader.** The `META-INF/services/<service>` files of the jars on the class path are embedded, and the providers they name are compiled and created through reflection. `ServiceLoader.load(Service.class)` finds them as on a JVM. Providers of the JDK itself (module `provides`) are not listed: the JDK uses its built-in defaults.
- **Strict mode.** Without `--strict` a method without implementation only stops the program when it is executed. The JDK always has some of these (see `<name>.unresolved.txt`), so `--strict` only looks at the program and its libraries.

## System proxies

With `java.net.useSystemProxies=true`, set before the first use of `ProxySelector`, the executable reads the proxies of the system: the Internet settings of the user on Windows (bypass entries are matched as the JDK does: as the start of the host name, without wildcards), what CFNetwork chooses on macOS, and GLib's proxy resolver (the settings of GNOME) on Linux, when it is installed. A proxy auto-configuration script, and automatic discovery, are not evaluated on Windows and macOS: only the proxies that are set there are used.

## Not there yet

A faster build (the JDK part is compiled again every time), a check of `Class.forName` calls against the configuration, and a distribution that does not need Maven.

## The runtime cache

The C runtime that every program is linked with is compiled once and kept in `~/.nabu/cache/runtime/<key>/` (another directory: `-Dnabu.cache.dir=...` or `NABU_CACHE_DIR`). The key is a hash of the runtime sources and headers, the compiler (its version), the target and the flags, so a new compiler or a changed runtime makes a new entry; old entries can be deleted at any time. `-Dnabu.runtime.cache=false` switches the cache off. It saves about 2.5 seconds per build.

## The distribution

`mvn package -pl native-image -am` puts a ready-to-use directory in `native-image/target/dist`:

```
bin/nabu-native-image        (Linux, macOS)
bin/nabu-native-image.cmd    (Windows)
lib/*.jar                    the compiler, the language support and the backend with the LLVM libraries
```

The launchers need a JDK 21 or later (`NABU_JAVA_HOME`, `JAVA_HOME` or the `PATH`); `NABU_JAVA_OPTS` holds options of the JVM that runs the compiler, for example `-Xmx3g`. An executable gets the class library of the JDK that builds it, so its program can use what that version has: virtual threads work with JDK 21, `StructuredTaskScope` and `ScopedValue` as they are final need JDK 25. The backend jar is about 500 MB, because it contains the LLVM libraries of its platform: a distribution is for one platform.


## Licenses

Nabu is under the Apache License 2.0. It does not contain the Java class library: the executable it builds contains the
OpenJDK classes the program can reach, compiled from the JDK that ran the build, and the file `lib/tzdb.dat` that is
copied from that JDK. The OpenJDK is under the GNU General Public License, version 2, with the
[Classpath Exception](https://openjdk.org/legal/gplv2+ce.html), which lets you distribute the executable under terms of
your choice. Nabu changes some of the JDK code it compiles, and that changed code stays under the OpenJDK license: when
you distribute an executable, include that license text and say where the source of the OpenJDK release can be had
(<https://openjdk.org/>). The file `NOTICE` in the root of the repository has the details.

## The differences report

| code | what happens |
| --- | --- |
| `NABU-N001` | a `native` method without an implementation: calling it stops the program |
| `NABU-N002` | a `MethodHandle` or `VarHandle` invocation that was not rewritten: calling it stops the program |
| `NABU-N003` | a method the build has no code for: calling it stops the program |
| `NABU-N004` | an API that is not supported: it throws `UnsupportedOperationException` |
| `NABU-N005` | no implementation, for a reason the build does not know |
| `NABU-N006` | a static field of a class outside the compiled closure: it keeps its default value |

The report lists what the program *can* reach according to the build, which is more than it does reach: a case deep in the JDK may never happen. The places of one class stand together, and of those one shows who calls it, the first of the group. The callers that are shown are the first ones the build found, not all of them. An empty report is not a proof that the executable behaves like the JVM.

**Failing the build.** `--fail-on-differences` fails when the report has any place. A small program has a handful; a Spring application has more than a
thousand, most in libraries that it never reaches, because the callers are a static over-approximation (dispatch goes to every class that could be there).
For those, keep a report that you have looked at, for example in the repository, and build with `--accept-differences <that file>`: only places that it
does not have fail the build. The file has to be somewhere else than the output directory, where the build writes its own report.
