# Building Nabu with `nabu build`

Nabu can build itself: `project.toml` in the root and a `module.toml` in each module describe the same build as the pom
files. **Maven stays the build of record.** CI and the releases use the pom files only, so nothing checks that the two still
agree: a dependency that changes in a `pom.xml` has to be changed in the `module.toml` next to it too.

```
nabu build            # the jars are in <module>/target/nabu/
nabu test             # the unit tests (not the *IT integration tests)
```

The `nabu` to use is one that is built from this repository (`mvn package -pl cli -am -DskipTests`), because the project
files need keys that older releases do not know.

## What is not built this way

- `compiler-test`: it uses `jpa-support` and `jpa-plugin`, which are not part of the Maven build either, and the Maven plugin.
- Packaging: the shaded jars, the distribution zips and the plugin descriptor of the Maven plugin.
- The integration tests (`*IT`), which Maven runs with failsafe.

## Platform

`native-backend` depends on the LLVM libraries of the machine that builds (`org.bytedeco:llvm:${platform}`). `nabu.lock`
holds those of the platform it was written on (Windows x86-64); on another platform run `nabu build --update`.

## Security

The policy is not part of `project.toml`, so a build does not need any external tool. To scan, put a policy in
`~/.nabu/security.toml` (or add `[security]` to a copy of the project) and run `nabu security gate build`. The tools are
installed with `nabu security tools install`; see the Nabu Secure page.
