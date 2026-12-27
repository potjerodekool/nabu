# Plan: `nabu build` (building a project without Maven or Gradle)

Status: plan, nothing built yet. Written 2026-12-02. Decisions of the owner are marked **[decided]**.

## Goal

`nabu build` reads `project.toml` and `module.toml` (the format that `tools/` already parses), fetches the dependencies,
compiles every module with the Nabu compiler and packages one jar per module. The JDK itself builds without a build tool
(`javac` + `jar`); Nabu should do the same, plus the three things the JDK does not do: dependency resolution, the order of
the modules and not compiling what did not change.

## Decisions

| Question | Decision |
|---|---|
| First result | **[decided]** classes + one jar per module. `run`, `test` and `native` come later. |
| Dependencies | **[decided]** own light resolver (reads the `.pom` files of the repositories, caches in `~/.nabu`). |
| Tests | **[decided]** later, as a separate command (`nabu test`, JUnit Platform Launcher). Test-scope dependencies are parsed and ignored for now. |
| File format | **[decided]** keep `project.toml` (workspace) and `module.toml` per module, extend them. |

## What exists

- `tools/`: `Parser` (night-config TOML) gives `Project` (modules, JDK range, repositories) and `Module` (name, version, JDK,
  dependencies with scope, repositories). `Tool.findJdkRange` collects the JDK ranges. No build logic, no resolver. Two tests.
- `compiler`: the compiler takes a source path, a class path and an output directory (`CompilerOptionBuilder`); the Maven plugin
  and the daemon use it. The `nabu` command (`cli/`) only knows `version`, `doctor`, `self-update`, `native-image`; the native
  image tool is started by reflection from the distribution, which is the pattern to follow.

## Design

New Maven module `build` (depends on `tools` and the compiler), started by `nabu build` through the same reflective hook as
`native-image`, so the small `cli` launcher stays small.

### 1. The model (`tools/`)

Extend `module.toml`, all keys optional with a default:

```toml
[module]
name = "com.example.core"
version = "1.4.2"
main = "com.example.core.Main"            # Main-Class of the jar

[sources]
main = ["src/main/java", "src/main/nabu"] # defaults
resources = ["src/main/resources"]

[dependencies]
"com.google.guava:guava" = { version = "32.1.3" }           # scope defaults to compile
"module:com.example.api" = {}                               # another module of the workspace
```

- Unknown keys are an error with the file name (night-config has no line numbers: the key path is enough).
- The existing parser reads `version` and `scope` of every dependency without a default: fix (scope `compile`).
- Validation: names unique, a cycle between the modules is an error naming the cycle, the JDK range of the module must
  contain the running JDK (`Tool.findJdkRange` becomes a check with a clear message; `preferred-distribution` is only
  information for now).

### 2. The resolver (`build/resolve`)

Smallest set that builds real projects, strict about the rest (fail with a message instead of guessing):

1. Repository client on `java.net.http`, layout `groupId/artifactId/version/artifactId-version.{pom,jar}`, cache in
   `~/.nabu/repository` in the same layout, SHA-256/SHA-1 checked against the `.sha1`/`.sha256` files, `--offline` uses the cache only.
2. POM reading: parent chain, `${property}` interpolation, `dependencyManagement`, `import` of BOMs, `optional`, `exclusions`.
3. Mediation as Maven does it: nearest definition wins, first one on a tie; scopes `compile` and `runtime` transitively, `provided`
   and `test` not transitively.
4. Version ranges: the `">=2.15.0, <3.0.0"` of the example file is read as an interval and resolves to the highest
   version in `maven-metadata.xml` that fits. Plain `1.2.3` is that version.
5. `nabu.lock` next to `project.toml`: every resolved artifact with its SHA-256. With a lock file the build uses exactly those
   versions; `nabu build --update` writes it again. (This is also what makes a build reproducible.)

Not in the first version: snapshots, classifiers other than `sources`, relocation, profiles in poms, repository
authentication.

### 3. The build (`build/`)

- Order the modules by their `module:` dependencies; compile one by one with the class path = resolved compile jars + the
  `target/classes` of the modules they depend on.
- Incremental on module level: a hash of the sources, the class path and the compiler version in
  `target/<module>/.nabu-state`; the same hash skips the module.
- Package `target/<module>/<name>-<version>.jar` with `java.util.jar`: classes, resources, a manifest with `Main-Class`,
  fixed entry times so the jar is the same on every run.
- Compiler messages as the compiler writes them now; a failing module stops the build and names the module.

### 4. Commands

```
nabu build [module...]   [--offline] [--update] [--release N]
nabu clean
nabu deps [module]       the resolved tree with the scopes and where each version came from
```

`nabu doctor` also reports the JDK against the range in `project.toml`.

## Steps (each is a commit that stands on its own, with tests)

| # | Step | Test |
|---|---|---|
| 1 | Model: defaults, unknown keys, module dependencies, cycle check, JDK check | unit tests next to `ParserTest` **(done, branch `build-tool`: 16 tests)** |
| 2 | Version syntax and ranges | unit tests (table of inputs) **(done, branch `build-tool`: 42 tests)** |
| 3 | Repository client and cache, checksums, offline | a local `file:` repository and a loopback HTTP server in the tests; no network in unit tests **(done, branch `build-tool`: 62 tests in the module)** |
| 4 | POM reading and mediation | fixture poms: parent, BOM, exclusion, optional, a conflict **(done, branch `build-tool`: 92 tests in the module, and the same 41 artifacts in the same order as Maven for six real dependencies)** |
| 5 | Compile one module with a fixed class path, jar | build the `tools` module itself **(done, branch `build-tool`: 110 tests in the module, `DogfoodTest` builds `tools`)** |
| 6 | Several modules, order, incremental skip, `nabu.lock` | a workspace of three modules with a real jar in a local repository **(done, branch `build-tool`: 131 tests in the module)** |
| 7 | CLI commands, `doctor`, documentation page on the site | CLI tests, a smoke test in `install/smoke-test.sh` **(done, branch `build-tool`: 143 tests in `build`, the commands tried from the real core distribution)** |
| 8 | Check on real input | resolve the dependencies of the petstore demo and compare the class path with Maven's (`mvn dependency:build-classpath`); build `tools` with Nabu and compare its jar contents with Maven's **(done, branch `build-tool`: both pass)** |

Step 8 is the one that shows whether the resolver is good enough: the petstore has several hundred transitive artifacts
with BOMs and exclusions, which is where a light resolver breaks.

## Later (not decided)

`nabu test` (JUnit Launcher, test scope), `nabu run`, `nabu native` (hand the jars to `nabu-native-image`), annotation
processors from dependencies (the JPA plugin uses them; Lombok is the hard case), a JDK download from `preferred-distribution`,
publishing to a repository, a daemon to keep the compiler warm between builds.

## Risks

- **Poms in the wild**: Maven's behaviour has many corners (profiles, activation, `<scope>import</scope>` inside imports).
  Mitigation: fail loudly on what is not supported, and use step 8 as the measure.
- **Annotation processors** of dependencies are not available through the Nabu compiler in the same way as in `javac`;
  a project that needs Lombok will not build in the first version.
- **Windows paths and long class paths**: pass the class path through an argument file when it gets long.
- The `tools` module is a prototype (`Tool.main` parses and drops the result): it may change shape; it has two tests only.

## Open points for the owner

1. The name of the lock file and whether it is committed by default (`nabu.lock`, committed).
2. Default source directories: also `src/main/nabu` for Nabu sources, or only what `[sources]` names?
3. The group of the artifact of a module (`module:` dependencies and the jar name need one): add `group` to `[module]`?

## Step 1: what was decided while building it

- `[sources] main` defaults to `src/main/java` and `src/main/nabu`, `resources` to `src/main/resources` (open point 2: change it by
  editing `MutableModule`; the build of step 5 skips a directory that does not exist).
- Module dependencies are written `"module:<name>" = {}` and name the module by its `[module] name`; no `group` was needed yet (open point 3).
- night-config keeps keys in a `HashMap`: the parser now reads the files into a `LinkedHashMap` tree, because the order of the
  dependencies is the order of the class path.
- `Checks.check(project, jdkFeature)` returns the problems (duplicate names, unknown or self dependencies, cycles, JDK outside the
  range of the module or, without one, of the project); `Checks.order(project)` is the build order. `Tool.main [project.toml]` prints them.

## Step 2: what was decided while building it

- New Maven module `build` (`nabu-build`, package `io.github.potjerodekool.nabu.build`), depends on `tools`. `Version` and
  `VersionRange` are in `...build.resolve`.
- `Version` orders like the `ComparableVersion` of Maven 3.9/3.10 (including `.X` counting as `-X` and MNG-6964). A test
  (`VersionVersusMavenTest`) compares all pairs of 80 version strings with the real `ComparableVersion` (`maven-artifact` as a test
  dependency only): the first version of the port failed it on `2.0-m1` against `2.0.0.M1`.
- `VersionRange` reads a plain version, `">=2.15.0, <3.0.0"` (all constraints must hold) and the notation of Maven (`[1.0,2.0)`,
  unions). A range picks the highest release that fits: never a snapshot, and a pre-release (alpha, beta, milestone, rc) only when a bound is
  one (Maven would pick `3.0.0-rc1` for `<3.0.0`; for a project file that is a surprise).
- Anything that is not a version (`~1.0`, `1.*`, `1.0,2.0`) is an error, not a version with odd letters.

## Step 3: what was decided while building it

- `MavenCoordinates` (group, artifact, version, classifier, extension) is checked: letters, digits and `. _ - +` only, no empty or `..`
  segment, because the parts of a project file become a path in the cache and a URL.
- `ArtifactFetcher` (`~/.nabu/repository`, same layout as Maven's): download to a temporary file in the target directory, check, then
  move into place; `<file>.sha256` is kept next to it for the lock file of step 6.
- Checksum: `.sha256` of the repository, else `.sha1`; no checksum file is an error unless `allowMissingChecksum`; a checksum that does
  not match is an error and **does not** fall through to the next repository (a mirror that serves something else must not be
  papered over). A file that is not found, or a repository that fails, does go on to the next one; the error then names every repository.
- `http:` is refused except for this machine (localhost, 127.x): a repository must be https. (Maven's `http` Nexus in `pom.xml` is one of the open
  code-scanning alerts.)
- `versions(group, artifact, repositories)` reads `maven-metadata.xml` (XML with doctype refused), keeps a copy per repository in the cache
  (`maven-metadata-<repository>.xml`), and uses the copy offline or when the repository cannot be reached. Something that is not metadata does not
  replace the copy. Versions that cannot be parsed are skipped.
- Checked once against the real Maven Central (not part of the tests): guava pom and jar, `jackson-core` has 32 versions, `>=3.0.0, <4.0.0` picks 3.3.0.
- Windows: `java -cp a;b`, not `a:b` (a source-file run of a smoke test failed on that, not on the code).

## Step 4: what was decided while building it

- `RawPom` reads one pom (XML without doctype); `PomModels` makes the effective model: parent chain (properties of a child override
  its parent, `${project.version}` is the version of the child even when it is written in the parent), management and dependencies inherited,
  `import` BOMs merged (what the pom manages itself wins over what it imports, an earlier import over a later one), the management giving
  version, scope and exclusions to dependencies that leave them out; a dependency that names a version keeps it.
- `DependencyResolver`: breadth first, nearest wins, the first declared at the same distance; the subtree of a losing version is not
  followed. Scopes follow Maven's table; an artifact reached in several scopes gets the widest and what hangs under it with it (a fixed point over
  all paths). The result is ordered depth first in the order of declaration, which is Maven's class path order.
- Supported dependency types: jar, bundle, ejb, maven-plugin, test-jar (classifier `tests`), pom. `system` scope and other types are errors.
- **Checked against Maven**: `mvn dependency:build-classpath` (runtime scope) for guava 32.1.3-jre, jackson-databind 2.17.0, spring-webmvc 6.1.5,
  hibernate-core 6.4.4.Final, httpclient5 5.3.1 and slf4j-api 2.0.12 gives 41 artifacts; the resolver gives the same 41, versions and order.
- Known gaps, for step 8 (the petstore) to show: the `dependencyManagement` of the *module* (a BOM such as Spring Boot's, which the petstore
  needs: a `[dependency-management]` table with `import` in `module.toml` is the likely answer) is not there yet; profiles are reported as not used
  (guava has some, so that warning appears often); no parallel downloads: the first resolution of those 41 artifacts took 43 s (3 requests per
  file), later ones come from the cache.

## Step 5: what was decided while building it

- **javac for `.java`** (owner, 2026-12-02), in-process through `javax.tools` of the JDK that runs the build; the Nabu compiler for `.nabu`. This follows the
  earlier decision that javac compiles Java and the Nabu compiler no longer does it as a product path (`--compile-language-support`).
- **One language per module for now** (owner): a module with both was refused; mixing was done afterwards (branch `build-mixed`, 2026-12-03): the Nabu compiler gets `COMPILE_LANGUAGE_SUPPORT` and compiles both languages, as the petstore's Maven plugin does. Java-only modules still go to javac. Java errors in a mixed module are less precise (the Nabu backend reports invalid bytecode, not a javac message).
- `ModuleBuilder.build(module, classpath, options)`: finds the sources in `[sources] main`, cleans `target/nabu/classes`, compiles, copies the
  resources, writes `target/nabu/<name>-<version>.jar`. The output is **`target/nabu/`, not `target/`**: the first dogfood run overwrote the
  `target/classes` of Maven and then compared the output with itself, which showed that a repository that is built with Maven and Nabu needs two
  directories.
- `--release` is the `[java] min` of the module (or `Options.release`, or the running JDK when there is none): a module is compiled against the
  API of the oldest Java it says it supports. `-proc:none`: annotation processors are not run (what javac does without `-proc` depends on the JDK
  version); a module that needs one is a later step. `module-info.java` is refused.
- The jar is the same bytes every time: manifest (with `Main-Class`, `Implementation-Title`, `Implementation-Version`, no times) first, entries in alphabetical
  order, all with the same time. A `Main-Class` that was not built is an error.
- Compiler messages: `src/main/java/a/Bad.java:3: error: ...` (relative to the module), at most 50 errors.
- **Dogfood** (`DogfoodTest`, `-Dnabu.network.tests=true`, needs the network): Nabu resolves night-config from Maven Central, builds `tools` (which has a
  `module.toml` now), the jar holds the same classes as the jar of Maven, and the classes parse the test `project.toml`.

## Step 6: what was decided while building it

- `WorkspaceBuilder.build(project.toml, only, options)`: checks the project (`Checks`), takes the modules in build order (`only` adds what they
  depend on), and for each module: dependencies from the lock or resolved, class path, build or skip.
- **Class path of a module**: its own dependencies of scope compile and provided; for every module it depends on that module's jar, then what that
  module offers (its own compile dependencies and what its modules offer): as in Maven, a compile dependency of `core` is on the class path of the
  module that depends on `core`. The first entry for an artifact wins. Dependencies of scope `test` are resolved as Maven does (decision of the user, 2026-12-03) and are in the lock; only compile, runtime and provided jars go on the class path.
- **`nabu.lock`**: plain lines (`format 3`, `module`, `declared <hash>`, `artifact g:a:v[:classifier][@ext] scope sha256`, and under an artifact
  `by module` or `by g:a:v` for who asks for it), in class path order,
  next to project.toml. Without an entry for a module the module is resolved and the lock written (also when its compile fails afterwards);
  with one, no pom is read: the locked jars are fetched (cache or repository) and each hash is checked. `declared` is a hash of the module's
  dependencies and repositories: when module.toml changes them the build stops with "out of date ... run with --update". `--update` (Options.update)
  resolves again. A jar with another hash than the locked one is an error that says so.
- **Not building again**: a fingerprint of module.toml, the sources, the resources, the class path (with the hashes), the release and the JDK
  version, kept in `target/nabu/.state`. The same fingerprint and a jar that is there: `UP_TO_DATE`. Because the jar is the same bytes for the same
  input (step 5), a change that gives the same classes (a comment at the end of a file) does not rebuild the modules that depend on it.
- Offline works with a lock and a local repository, even when the repository itself is gone (tested).
- Not done: parallel builds of modules that do not depend on each other; a module-level `dependencyManagement` (step 8); a `nabu.lock` option that
  refuses to write (`--locked`, for CI): a candidate for step 7.

## Step 7: what was decided while building it

- `BuildCommand` (module `build`) is the front door, `BuildCommand.run(args, out, err)`, called by reflection from `Nabu` like the native backend. It is a
  runtime dependency of `cli`, so the core distribution (`nabu-<version>.zip`, lib/) has it, with `tools` and night-config; `tools` no longer
  drags junit-jupiter-api into the distribution (it was a compile dependency).
- Commands `build [module...]`, `clean`, `deps [module]`, `check`; options `--project/-p`, `--offline`, `--update`, `--locked`, `--release`. Exit codes 0, 1 (build or
  project fails), 2 (command line). `--locked`: no resolving and no writing of nabu.lock (for a server); it cannot be combined with `--update`.
- `nabu deps` always resolves (never reads or writes the lock) and prints the winners as a tree with the scope when it is not compile; module dependencies come first.
  It showed the real output for guava: six artifacts and the profile warning.
- `nabu doctor` runs `check` when there is a project.toml in the current directory.
- `nabu clean` removes `target/nabu` of every module and nothing else (not nabu.lock, not target/classes).
- A project with dependencies must name a repository: there is no implicit Central. The error says what to add.
- The smoke test (`install/smoke-test.sh`) builds, builds again (up to date), runs the jar, and cleans; tried locally through the core zip.
  Page: `site/build/index.md` with a nav entry; `.gitignore` now lets `site/build/` and the module `build/` in.
- Not checked: a Jekyll build of the page (no Ruby here); the deploy-docs workflow builds it.

## Step 8: what was decided and found while checking against real input

- **Module-level dependency management** (the open point of steps 4 and 7): a `[dependency-management]` table in `module.toml` and `project.toml` with `import = ["g:a:v", ...]`
  (BOMs) and `"g:a" = { version, scope }`. It gives a version to a dependency that names none (`version` is optional in `[dependencies]` now) and replaces the version of
  that artifact anywhere below the dependencies, as the dependencyManagement of the root of a Maven project does; exclusions that a BOM manages are added
  (also to direct dependencies: that was a bug of the first version, found by a test). Own entries win over BOMs, an earlier BOM over a later one, a version written
  in `[dependencies]` over all of them. The lock's `declared` hash includes it.
- **The petstore** (`PetstoreResolutionTest`, `-Dnabu.network.tests=true`; `src/test/resources/petstore/`): `module.toml` with the dependencies of petstore-demo and the Spring Boot BOM 4.1.0,
  against `maven-classpath.txt`, the output of `mvn dependency:build-classpath -DincludeScope=runtime` (91 jars). Nabu resolves **the same 91 jars with the same versions in the same order**.
- Two mistakes of mine on the way, kept here because they cost time: Maven's property is `-DincludeScope`, not `-Dmdep.includeScope` (the first list had 121 jars, 30 of them
  test libraries), and the petstore pom has a **test** dependency (`spring-boot-starter-webmvc-test`) that takes part in Maven's mediation: `spring-boot-starter-test` has
  spring-core as a direct child, which is nearer than any path in the main dependencies, so Maven puts spring-core, commons-logging, byte-buddy and the two jakarta jars at the end of
  the class path, in the test branch. First Nabu left test dependencies out on purpose; the user chose Maven's behaviour (2026-12-03), so the test dependency is now resolved and the expected list is the full Maven output: the same 91 jars, in the same order, with those five at the end.
- **tools**: `DogfoodTest` (step 5) is the other half of this step: Nabu builds `tools` from Maven Central's night-config and the jar has the classes of Maven's jar.
- **Not possible**: building petstore-demo itself with Nabu: it mixes `.nabu` and `.java` sources (one language per module for now), runs Spring AOT first, and needs annotation processing for nothing but
  it compiles generated sources. That is the next real target after mixing languages and processors.

## Where this stands (2026-12-03)

Steps 1 to 8 are done on branch `build-tool`; all tests of `tools` (20), `build` (155, two need the network and run with `-Dnabu.network.tests=true`) and `cli` (21) pass; nothing is merged
to main. Open, in the order they probably matter: a module with both `.java` and `.nabu` sources, annotation processors (Lombok, MapStruct, Hibernate's), `nabu test` and test-scope
dependencies, parallel downloads and module builds (the first resolution of the petstore takes about 40 s), `nabu run` and `nabu native`.

## nabu test (branch `build-test`, 2026-12-03)

Follow-up asked by the user ("1,2,3": tests, annotation processors, parallel downloads - in that order).

- `[sources] test` / `test-resources` in module.toml (default `src/test/java`, `src/test/nabu`, `src/test/resources`); `Module.testSources()`/`testResources()`.
- `nabu test [module...]` = build, then per requested module (not the modules it needs): `ModuleBuilder.buildTests` compiles into `target/nabu/test-classes` (javac, or the Nabu
  compiler for Nabu or mixed sources), then `TestRunner` starts a JVM with `junit-platform-console` (`ConsoleLauncher execute --scan-classpath`).
- The launcher is not something the user lists: Nabu takes the version of the `org.junit.platform:junit-platform-engine|commons|launcher` jar on the test class path and
  resolves `junit-platform-console` in that version; it is in nabu.lock as module `<name>:junit-console` (so `--locked` works, and its hashes are checked).
- Found while testing: the launcher ignores a `--scan-classpath` root that is not on the class path (0 tests found, exit 2), so the test-classes directory is first on it.
- Tests: `BuildCommandTest` (no test sources, no JUnit, compile error), `TestCommandNetworkTest` with real JUnit 5.11.4 (pass, fail, lock, `--locked --offline`, build does not run tests).

## Annotation processors (same branch, 2026-12-03)

- A table `[annotation-processors]` (`"g:a" = { version }`), not a dependency scope: Lombok has to be on the class path *and* the processor path, and a TOML key cannot be used twice.
- Resolved on its own, like Maven's annotationProcessorPaths, locked as module `<name>:processors`, passed to javac as `-processorpath` with `-proc:full` and `-s target/nabu/generated-sources`.
  Without the table `-proc:none` stays (a processor that is only on the class path does not run). The processor jars are in the fingerprint, so another processor rebuilds the module.
- Modules with Nabu sources and processors are refused (the Nabu compiler has its own processing, not tried here). Lombok is tested (`LombokNetworkTest`, `@Data` with 1.18.48 on JDK 25; 1.18.36 crashes `javac` on JDK 25).
- Test: `AnnotationProcessorTest` builds a real processor with ModuleBuilder, publishes it in a file repository, and a module uses the class it generates.

## Parallel downloads (same branch, 2026-12-03)

- While the resolver walks the tree (one thread, same order, same result) it starts downloads in the background (virtual threads, at most 8 at a time): the pom of every
  artifact that is reached and the jar of every artifact that wins. Errors in a background download are left to the walk, which asks for the file again and reports them.
  `ArtifactFetcher` has one lock per cache file (the same artifact is downloaded once) and remembers which repository it downloaded a file from (so `Resolved.repository` does
  not depend on which thread was first; a test caught that).
- Measured: `PetstoreResolutionTest` with an empty cache (91 jars, Spring Boot 4.1.0 BOM), Maven Central, this machine: before 47.4 s and 44.9 s; after 21.4, 21.6, 20.0 s
  and with the final code 22.0, 23.5 s. The result is the same 91 jars in the same order (the test checks that). Not tried: more than 8 at a time, prefetching parent poms.
- Not done: building independent modules in parallel.

## nabu as a native executable (2026-12-25)

`nabu` itself can be made a native executable with GraalVM; it then starts without a JVM, and still needs a JDK to build
with (`NABU_JAVA_HOME`, `JAVA_HOME` or `javac` on the `PATH`):

```
mvn package -pl cli -am -DskipTests
unzip cli/target/nabu-*.zip -d dist
native-image -cp "dist/lib/*.jar, one by one, joined with the path separator" -o nabu io.github.potjerodekool.nabu.cli.Nabu
```

The configuration is in `cli/src/main/resources/META-INF/native-image` (made with the tracing agent; `-H:+AllowJRTFileSystem`
and the message bundles of `javac`). The workflow `native-nabu.yml` builds it and lets it build, run and test a project.
It is not part of the releases.

What it cannot do, because an executable cannot load classes from a jar: annotation processors (`[annotation-processors]`,
refused with a message) and plugins in `~/.nabu/plugins`. It has no native backend (`nabu native`). The Java version
that `reproduce` and the provenance name is that of the GraalVM that made the executable, not of the JDK it builds with.
A path through the code that no run of the agent took may fail for a class or resource that is not in the image.

## Behind a proxy

`nabu` uses `HTTPS_PROXY`, `HTTP_PROXY` and `NO_PROXY` (lower or upper case) for everything it fetches itself: dependencies,
keys, the revocation list, tools and updates. Java properties set in `NABU_JAVA_OPTS` (`-Dhttps.proxyHost` and the like)
win over them. A proxy that asks for a user name is not supported; `nabu` says so. `NO_PROXY` takes host and domain names,
not address ranges.
