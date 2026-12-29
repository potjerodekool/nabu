---
layout: page
title: Building without Maven or Gradle
---

`nabu build` builds a project from two kinds of small files, without Maven or Gradle: it fetches the dependencies from a Maven repository, compiles every module, and packs one jar per module. It does what the JDK does with `javac` and `jar`, plus the parts a build tool is for: the dependencies, the order of the modules, and not building again what did not change.

<div class="callout callout-info" markdown="1">
**Early.** What is described here works and is tested, but it is the first version: publishing is missing. See [what is not there yet](#what-is-not-there-yet).
</div>

## A first project

```
project.toml
hello/module.toml
hello/src/main/java/demo/Hello.java
```

`project.toml` names the modules of the workspace:

```toml
[workspace]
members = ["hello"]

[java]
min = 21
```

`hello/module.toml` describes one module:

```toml
[module]
name = "demo.hello"
version = "0.1"
main = "demo.Hello"
```

```
$ nabu build
demo.hello  built       hello/target/nabu/demo.hello-0.1.jar
wrote nabu.lock
1 module: 1 built, 0 up to date (0.4 s)

$ java -jar hello/target/nabu/demo.hello-0.1.jar
```

A second `nabu build` says `up to date` and does nothing.

## The files

### project.toml

| Key | |
|---|---|
| `[workspace] members` | the directories of the modules; each has a `module.toml` |
| `[java] min`, `max`, `recommended`, `preferred-distribution` | the Java versions of the project; `min` is required. A module without a `[java]` table of its own uses this one. `nabu check` and `nabu build` stop when the JDK that runs them is outside the range |
| `[dependency-management]` | versions and BOMs for every module, see below |
| `[repositories]` | `name = "https://..."`: where artifacts are fetched from, in this order, after those of the module |

### module.toml

| Key | |
|---|---|
| `[module] name`, `version` | the name and version; the jar is `target/nabu/<name>-<version>.jar` |
| `[module] main` | the `Main-Class` of the jar, checked: the class has to be built |
| `[java]` | as in project.toml, for this module. The module is compiled with `--release <min>` |
| `[sources] main` | source directories, default `["src/main/java", "src/main/nabu"]`; directories that do not exist are skipped |
| `[sources] resources` | resource directories, default `["src/main/resources"]`; their files go into the jar as they are |
| `[sources] test`, `test-resources` | test source and resource directories, default `["src/test/java", "src/test/nabu"]` and `["src/test/resources"]` |
| `[dependencies]` | see below |
| `[antlr]` | `version`, `sources` (directories with `.g4` files, default `["src/main/antlr4"]`), `visitor`: the parsers are generated before compiling; the package is what the `@header` of the grammar says |
| `[test] jvm-options` | options of the JVM that runs the tests; `${group:artifact}` is the jar of that artifact on the test class path |
| `[[copy]]` | `from`, `into`, `include` (glob patterns): files that go into the jar under the directory `into` |
| `[annotation-processors]` | annotation processors, see below |
| `[dependency-management]` | versions and BOMs for this module, see below |
| `[repositories]` | repositories for this module, tried before those of the project |

A key that Nabu does not know, or a value of the wrong type, is an error that names the file and the key; a typo does not silently build something else.

### Dependencies

```toml
[dependencies]
"com.google.guava:guava" = { version = "32.1.3-jre" }
"com.fasterxml.jackson.core:jackson-databind" = { version = ">=2.15.0, <3.0.0" }
"org.example:driver" = { version = "1.2", scope = "runtime" }
"module:com.example.core" = {}
```

- `"group:artifact"` with a `version` and an optional `scope` (`compile` is the default; `runtime`, `provided` and `test`). Without a `version` the [dependency management](#dependency-management) gives one.
- The version is one version, or a range: `">=2.15.0, <3.0.0"` (all constraints must hold; `>=`, `>`, `<=`, `<`, `=`), or the notation of Maven (`[1.0,2.0)`, `(,1.0],[1.2,)`). A range takes the highest release that fits. Alpha, beta, milestone, rc and snapshot versions are chosen only when a bound of the range is one itself.
- `"module:<name>"` is another module of the workspace. It is built first, its jar is on the class path, and so is what it needs in `compile` scope. With `scope = "provided"` it is not passed on to the modules that depend on this one; with `scope = "test"` only the tests see it.
- `"group:artifact:classifier"` names a classified jar. `${platform}` in the classifier is the machine that builds (`windows-x86_64`, `linux-arm64`, `macosx-arm64`, ...); `nabu.lock` holds what was resolved on the machine that wrote it.
- The `by` lines under an artifact in `nabu.lock` say who asks for it: `module` for what `module.toml` declares, else the artifact. They are what the SBOM of Nabu Secure shows as direct and transitive. A lock written by an earlier Nabu has none; `nabu build --update` adds them. A Nabu from before them refuses such a lock (`format 3`).
- `license` and `supplier` lines in `nabu.lock` say what the POM of an artifact says about it; they are in the SBOM. The supplier of your own product is `supplier` under `[security.sbom]`.
- Dependencies of scope `test` are resolved too, and taking part in choosing versions and order as in Maven, but they are not on the class path of the module (and they are in `nabu.lock`).

### Annotation processors

An annotation processor runs only when the module names it, in its own table. They go on the processor path of `javac`, with what they need, and not on the class path (a Maven `annotationProcessorPaths`):

```toml
[dependencies]
"org.mapstruct:mapstruct" = { version = "1.6.3" }

[annotation-processors]
"org.mapstruct:mapstruct-processor" = { version = "1.6.3" }
```

A processor that is only on the class path is not run. The processors are resolved on their own (the dependency management of the module applies), and are in `nabu.lock` as the entry `<module>:processors`. What they generate goes to `target/nabu/generated-sources` and the classes are in the jar. The same processors run when the tests are compiled.

This works for a module with Java sources, with Nabu sources and with both: the Nabu compiler runs the processors of the processor path too (and, like with `javac`, none that is only on the class path). The processor is loaded from its own class loader, which is closed when the compilation ends. Lombok works as it does in Maven: `"org.projectlombok:lombok"` as a `provided` dependency and in `[annotation-processors]`, in a version that supports the JDK that runs the build (1.18.48 on JDK 25; 1.18.36 does not start on it and `javac` stops with an `ExceptionInInitializerError`).

### Dependency management

A framework that publishes a BOM (Spring Boot, for example) tells you the versions that belong together. Import it, and name dependencies without a version:

```toml
[dependency-management]
import = ["org.springframework.boot:spring-boot-dependencies:4.1.0"]
"io.swagger.core.v3:swagger-core-jakarta" = { version = "2.2.52" }

[dependencies]
"org.springframework.boot:spring-boot-starter-webmvc" = {}
"org.springdoc:springdoc-openapi-starter-webmvc-ui" = { version = "3.1.0" }
```

- `import` lists BOMs as `group:artifact:version`: poms with a `dependencyManagement`. An earlier BOM wins over a later one, and an entry you write yourself (`"group:artifact" = { version = ..., scope = ... }`) wins over a BOM.
- What is managed gives a version to a dependency that names none, and **replaces the version of that artifact wherever it occurs**, also deep below other dependencies; that is what makes the versions of a BOM belong together. A version you write in `[dependencies]` is kept. Exclusions that a BOM gives to an artifact are added to it.
- The table can be in `project.toml` (for every module) and in `module.toml`; the module's own entries and BOMs come first.
- A dependency without a version that nothing manages is an error that says so. `nabu.lock` notices a change in the management as it does a change in the dependencies.

What a dependency needs is resolved as Maven does it: the `.pom` files are read (parents, properties, `dependencyManagement`, BOM imports), the version of the path nearest to the module wins and at the same distance the one declared first, `optional` dependencies and exclusions are respected, and a scope is the widest in which an artifact is needed. This is checked against Maven: for the dependencies of the [petstore demo](https://github.com/potjerodekool/petstore-demo) (Spring Boot 4.1 with JPA and Hibernate, springdoc and H2, through the BOM above) Nabu resolves the same 91 jars, in the same order, as `mvn dependency:build-classpath`, and the same holds for a set of other real dependencies (guava, jackson-databind, spring-webmvc, hibernate-core, httpclient5).

As in Maven, the `test` dependencies of a module take part in choosing the version of an artifact: a test dependency that is nearer can pull a jar to another version or to another place on the class path. The jars of the `test` scope themselves are not on the class path of the module.

There is no repository unless you name one: a project with dependencies needs

```toml
[repositories]
central = "https://repo1.maven.org/maven2"
```

in its `project.toml`. Repositories must be `https:` (a repository on this machine may be `http:` or `file:`). Files are checked against the `.sha256` or `.sha1` file of the repository and refused when they do not match.

### A repository with a login

A private repository (Nexus, Artifactory, GitHub Packages, ...) is named in `[repositories]` like any other. Its login is never in the project: it is in `~/.nabu/settings.toml`, under the name of the repository, as the `<servers>` of Maven's `settings.xml`:

```toml
# project.toml
[repositories]
central = "https://repo1.maven.org/maven2"
acme = "https://repo.acme.example/maven"
```

```toml
# ~/.nabu/settings.toml
[repository.acme]
username = "deploy"
password = "${env:ACME_REPO_PASSWORD}"

# or a token, sent as "Authorization: Bearer ..."
# token = "${env:ACME_REPO_TOKEN}"
```

- `${env:NAME}` is read from the environment when the repository is used. A literal password works too, but then the file must be readable by you only (`chmod 600`): otherwise the build warns.
- On a build server the environment alone is enough: `NABU_REPOSITORY_ACME_TOKEN`, or `NABU_REPOSITORY_ACME_USERNAME` and `NABU_REPOSITORY_ACME_PASSWORD`. The name of the repository is in capitals, with `_` for every character that is not a letter or a digit (`acme-releases` gives `NABU_REPOSITORY_ACME_RELEASES_TOKEN`). The environment wins over the file.
- The login is sent over `https:` only (or to a repository on this machine), and only to the host of the repository: a redirect to another host, such as a storage service, is followed without it.
- A repository that answers 401 or 403 gives an error that says whether the login was missing or refused. The login itself is never printed.

## Commands

```
nabu build [module...] [options]   build the modules (all, or those named and what they need)
nabu test [module...] [options]    build the modules, then compile and run their tests
nabu run [module] [options] [-- args]   build the module, then run its main class
nabu native [module] [options] [-- args]   build the module, then compile it to an executable
nabu clean [options]               remove target/nabu of every module (not nabu.lock)
nabu deps [module] [options]       show the dependencies a module resolves to, as a tree
nabu check [options]               read the project files and report what is wrong, without building
```

| Option | |
|---|---|
| `--project`, `-p <file>` | the workspace file (default `project.toml` in the current directory) |
| `--offline` | use the local repository (`~/.nabu/repository`) only |
| `--update` | resolve again and write `nabu.lock`, also for modules that it has |
| `--locked` | use `nabu.lock` as it is; fail instead of resolving or writing it |
| `-j`, `--jobs <n>` | compile *n* modules at the same time: modules that do not depend on each other. Default: the number of processors, at most 4. `-j 1` builds one by one |
| `--release <n>` | compile for Java *n* instead of the `min` of the module |

Dependencies are resolved one module at a time (resolving writes `nabu.lock`); compiling is done in parallel for modules that do not depend on each other. Nabu sources are compiled one module at a time, the Java compiler runs at the same time. Tests (`nabu test`) run after all modules are built, one module at a time. Measured with a synthetic workspace of six independent modules of 800 classes each and an app that depends on them: from a clean `target`, `-j 1` took 37 s and `-j 4` took 17 s (the first `-j 1` run was 60 s, with a cold disk cache); the result is the same, a build that is up to date takes 1.3 s either way.

### nabu run

`nabu run [module] [-- args]` builds the module and starts its main class (`main` in the `[module]` table) in a JVM of the JDK that runs Nabu, in the directory of the module. The class path is the jar of the module, its `compile` and `runtime` dependencies and those of the modules it depends on. What comes after `--` goes to the program, and its exit code is the exit code of the command. Without a module name the one module with a main class is run; with more of them a name is needed. The petstore demo starts with `nabu run` in its directory.

### nabu native

`nabu native [module] [-- options]` builds the module and gives its class path (the same as for `nabu run`) and its main class to the native backend, as `nabu native-image --class-path <path> -o <module name> -d <module>/target/nabu/native <options> <main>`. What comes after `--` goes to `nabu native-image` as its options, for example `-- --opt NONE`. The executable is `target/nabu/native/<module name>`. It needs the native backend (`nabu self-update --native`); without it the command says so. Checked with a hello-world module: the executable runs and gets its arguments. The `[native]` table of `module.toml` says what the build of this module needs besides the class path:

| Key | |
|---|---|
| `aot = "spring"` | runs Spring Boot's AOT step first (`SpringApplicationAotProcessor`, as `spring-boot:process-aot`): its generated sources are compiled with `javac` and, with the hints and proxy classes it writes, put in front of the class path (`target/nabu/aot`). A Spring Boot application does not start as a native image without it |
| `exclude = [...]` | class name prefixes that the native build treats as not on the class path (`--exclude`) |
| `options = [...]` | other options for `nabu native-image`, before those after `--` |
| `remove-services = [...]` | service interfaces whose `META-INF/services` entry is taken out of the jars on the class path, in copies in `target/nabu/native/patched` (the jars in the repository do not change): for a service that cannot work in a native image, such as Hibernate's ByteBuddy provider `org.hibernate.bytecode.spi.BytecodeProvider`. |

The petstore demo has such a table. With it `nabu native -- --opt NONE` builds `petstore-demo.exe` (210 MB) in about 130-145 s on the machine that this was measured on, and the executable serves the API, `/v3/api-docs` and the Swagger UI; Spring Boot starts in about 1 s.

### nabu test

`nabu test` builds the modules and then, for each module that was asked for (all, when none is named; not the modules they need), compiles `src/test/java` and `src/test/nabu` into `target/nabu/test-classes` and runs the tests on the JUnit Platform, in a JVM of its own. The class path of the tests is the jar of the module, its dependencies of every scope (the `test` scope too) and what the modules it depends on offer.

Options for the tests:

| Option | |
|---|---|
| `--tests <pattern>` | only these test classes: `Name` (also the simple name of a class in a package), `pkg.Name`, a pattern with `*` (`app.*`, `*IT`), or `Class#method`. Repeatable. A pattern that matches nothing is an error that lists the test classes |
| `--tag <expr>` | only tests with this JUnit tag (a tag expression); repeatable |
| `--exclude-tag <expr>` | not the tests with this tag; repeatable |

The JUnit XML reports (`TEST-*.xml`, as Maven's surefire writes them) are in `<module>/target/nabu/test-reports`. Checked with `petstore-demo`: `nabu test --tests OpenApiDocsTest` runs the 3 tests of that class, not all 12.

```toml
[dependencies]
"org.junit.jupiter:junit-jupiter" = { version = "5.11.4", scope = "test" }
```

The module needs a JUnit in `test` scope. Nabu adds the console launcher (`org.junit.platform:junit-platform-console`) in the version of the JUnit Platform that the module uses; it is in `nabu.lock` as the entry `<module>:junit-console`. The output is the summary of the launcher; the exit code is 1 when a test fails. A module without test sources is reported as such. `nabu build` does not compile or run tests.

`nabu doctor` also runs `nabu check` when there is a `project.toml` in the current directory. The exit code is 0, 1 when the build or the project fails, and 2 when the command line is not understood.

```
$ nabu deps demo.api
demo.api
  module demo.hello
  com.google.guava:guava:32.1.3-jre
    com.google.guava:failureaccess:1.0.1
    com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava
    com.google.code.findbugs:jsr305:3.0.2
    org.checkerframework:checker-qual:3.37.0
    com.google.errorprone:error_prone_annotations:2.21.1
    com.google.j2objc:j2objc-annotations:2.8
  warning: the pom of com.google.guava:guava:32.1.3-jre@pom has profiles with dependencies; profiles are not used
```

## nabu.lock

The first build resolves the dependencies and writes `nabu.lock` next to `project.toml`: for every module the artifacts it resolved to, in class path order, with the SHA-256 of each file. Commit it. With the lock no `.pom` is read and no version is chosen: the build gets exactly these files and refuses one with another hash.

- The lock stays valid while `module.toml` asks for the same dependencies and repositories. When it changes them the build stops with *out of date*; run `nabu build --update`.
- A jar whose hash differs from the locked one is an error. If the artifact was republished on purpose, `--update` accepts it.
- On a build server use `--locked`: it never resolves and never writes, so a lock that is not complete or not current fails the build instead of being fixed on the fly.
- With the lock and a filled `~/.nabu/repository` the build works without a network (`--offline`).

## What is built, and when again

A module is compiled by the compiler of the JDK that runs the build (`javac`) for `.java` files, and by the Nabu compiler for `.nabu` files. The classes go to `target/nabu/classes` and the jar to `target/nabu/`: not `target/classes`, so that a project that is also built with Maven or Gradle keeps what they make.

The jar has the same bytes every time for the same input: the manifest holds nothing that changes, the entries are in alphabetical order and have one time. A module is not built again when its `module.toml`, sources, resources and class path (with the hashes of the jars) and the Java release are what they were at the last build. Since the jar of a module does not change when its classes do not, a change that gives the same classes (a comment) does not build the modules that depend on it either.

## A real project: the petstore demo

[`petstore-demo`](https://github.com/potjerodekool/petstore-demo) (its own repository on GitHub) has a `project.toml` and a `module.toml` next to its `pom.xml`, and `nabu build` builds it as Maven does: the Nabu sources of `src/main/nabu` and the generated Java API of `src/generated/java` in one module (`[sources] main`), against the 91 jars of Spring Boot 4.1, JPA, springdoc and H2. A build from scratch takes about six seconds once the jars are in `~/.nabu/repository`. The jar starts with the same dependencies as the Maven build (Tomcat on port 8080, all endpoints answer) and `nabu test` runs its 12 tests, which pass.

Not part of the Nabu build (use the `pom.xml` for these): generating the API from `openapi.json` and the Spring AOT step of the native image.

## What is not there yet

- A module with only Java sources is compiled by `javac`. A module with Nabu sources, or with both, is compiled by the Nabu compiler, which then compiles the Java sources too (as the petstore demo does), so Java and Nabu can use each other. The Nabu compiler checks Java less than `javac` does: a type error in Java may show up as `Invalid bytecode generated` instead of a message with a line.
- `module-info.java` is supported in a module with only Java sources: what it requires goes on the module path.
- Publishing is not there.
- Profiles in poms are not used (a warning says so), and snapshots and relocations are not supported.
- Modules that do not depend on each other are built one after the other.
