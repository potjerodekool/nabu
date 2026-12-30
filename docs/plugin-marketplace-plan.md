# Plugins from a marketplace: plan

Status: the seven steps are built. The public marketplace is https://potjerodekool.ddns.net/marketplace-api.

## Goal

A project declares the plugins it needs (compiler plugins now, Nabu Secure tools and adapters later). `nabu build` (and the Maven
plugin) downloads what is missing, checks the signature, and locks what it used in `nabu.lock`. The marketplace is a register to find
plugins: it does not host them. A plugin is published as a Maven artifact (Maven Central or any other repository, also a private one
that needs a login) or as a GitHub release.

## What there is now

- `PluginRegistry` loads `plugin.xml` from the class path and from every jar in `~/.nabu/plugins`, for the user, not for a project.
  All plugin jars share one loader (`SharedLoader`), so the dependencies of two plugins can clash. Errors while loading are ignored.
- `PluginHandler` builds the plugin id from the text of every element and starts with `null`, so the check for a plugin that was
  already loaded does not work.
- `nabu build` resolves Maven dependencies (`build/resolve`) and locks them with their SHA-256 in `nabu.lock`. Repositories have no
  authentication.
- Nabu Secure verifies PGP signatures of Maven artifacts (`security-pgp`, `SignatureCheck`) and ed25519 signatures (`.nabu-sig`,
  `Signatures`), with a keyring and revocations. Its tools come from a signed `catalog.toml`; the output formats are built in
  (`OutputFormats`), one of them is `nabu-findings`.
- The marketplace (separate repository, Spring Boot) stores uploaded zip files, one version per plugin, without an id, a kind, a
  checksum or a signature.

## Declaring plugins

Like Maven: `project.toml` holds the versions and what applies to every module; a module adds, configures or switches off.

```toml
# project.toml
[repositories]
central = "https://repo.maven.apache.org/maven2"
acme = "https://repo.acme.local/maven"          # may need a login, see below

[plugins]                                       # active in every module
"io.github.potjerodekool.nabu.plugin.jpa" = { version = "1.2.0" }

[plugin-management]                             # versions only; a module activates them
"com.acme:internal-scanner" = { version = "3.1", repository = "acme" }
```

```toml
# module.toml
[plugins]
"com.acme:internal-scanner" = {}                            # version from plugin-management
"io.github.potjerodekool.nabu.plugin.jpa" = { enabled = false }
```

- A key with a colon is Maven coordinates (`groupId:artifactId`) and needs no marketplace. A key without one is a marketplace id,
  which the marketplace resolves to its source (Maven coordinates or a GitHub release).
- Plugin configuration (options of the plugin) comes in a later step: `{ version = "1.2.0", options = { ... } }`.

## Repositories with a login

The credentials are never in the project: they are in `~/.nabu/settings.toml`, by the name of the repository, like the `<servers>`
of Maven's `settings.xml`.

```toml
# ~/.nabu/settings.toml
[repository.acme]
username = "deploy"
password = "${env:ACME_REPO_TOKEN}"     # or a literal value; the file is readable by the user only
# token = "${env:ACME_TOKEN}"           # bearer token instead of basic auth
```

- `Transport` sends the header for that repository only, and only over HTTPS (a login over HTTP is refused).
- Environment variables only (`NABU_REPOSITORY_ACME_USERNAME` / `_PASSWORD` / `_TOKEN`) for CI.
- Later, optionally: read the `<servers>` of `~/.m2/settings.xml` (not the encrypted passwords).

## Resolving and locking

At `nabu build`, for every plugin that a module uses:

1. Marketplace id: ask the marketplace for the source and the versions (`GET /api/v1/plugins/{id}`). Not needed when `nabu.lock`
   already has the plugin at that version.
2. Maven source: resolve the artifact and its dependencies with `DependencyResolver`, from the repositories of the project.
   GitHub source: download the release asset (a zip with the plugin jar and `lib/`) and its `.nabu-sig`.
3. Check the signature (PGP `.asc` for Maven, `.nabu-sig` for a GitHub release) against the trusted keys (below), and that the jar has
   a `plugin.xml` with the expected id.
4. Write to `nabu.lock`: a `plugin` line (id, version, source, key fingerprint) and the `artifact` lines with their SHA-256.
5. Store the files in the shared cache (`~/.nabu/cache`, the same as for dependencies).

With a complete `nabu.lock` a build needs neither the marketplace nor the network when the cache has the files.

`nabu plugins search <text> | info <id> | add <id> [--module m] | remove <id> | update [id] | list` edit `project.toml` /
`module.toml` and the lock file.

## Trust

- Every plugin must be signed. An unsigned plugin is refused, unless the project allows that one explicitly (by id and SHA-256), the
  same as `--accept-unverified` of `nabu security tools install`.
- Trusted keys: the keys in `signing.trusted-keys` of the security policy, and the key that was locked when the plugin was added
  (trust on first use, shown with its fingerprint). A new version signed with another key stops the build until `nabu plugins update
  --accept-key <fingerprint>`.
- Revoked keys (`Revocations`) apply as for Nabu Secure.

## Compiler

- `PluginRegistry` gets the list of plugins for the compilation (the jars of every plugin and its dependencies), next to what it finds
  on the class path and in `~/.nabu/plugins` (which stays, for what Nabu installs itself, such as the native backend).
- One class loader per plugin, parent the compiler; the cache of loaders (for the daemon and mvnd) stays, keyed by the set of jars.
- Fix the plugin id in `PluginHandler`; report a plugin that cannot be loaded instead of ignoring it; with two versions of the same id,
  the one the project declares wins.

## Maven plugin

The Maven plugin downloads missing plugins as well, through Maven's own resolver, so repositories, mirrors, proxies and logins of
`settings.xml` work as for any other dependency:

```xml
<configuration>
    <compilerPlugins>
        <plugin>io.github.potjerodekool.nabu.plugin.jpa:1.2.0</plugin>   <!-- marketplace id -->
        <plugin>com.acme:internal-scanner:3.1</plugin>                   <!-- Maven coordinates -->
    </compilerPlugins>
</configuration>
```

A marketplace id is resolved to coordinates through the marketplace; the signature is checked as in `nabu build`.

## Nabu Secure plugins

Two kinds, both declared in `[plugins]` and activated by the security policy:

- `security-tool`: a jar with a catalog fragment (`security-tool.toml`, the format of a `[[tool]]` in `catalog.toml`). Data only. An
  internal tool that writes `nabu-findings` needs only this.
- `security-adapter`: code that reads the output of a tool. A new SPI `OutputFormat` in `security-api`
  (`List<Finding> parse(String text, String tool, String category, Path root)`), announced in `plugin.xml`
  (`<security-output-format name="acme-json" implementationClass="..."/>`). `OutputFormats` asks the built-in formats first, then the
  plugins. An adapter runs in the Nabu process, so the policy can limit the keys that may sign one.

## Marketplace (separate repository)

The API may change; the frontend is adapted later.

- Removed: upload of files, `FileStorageService`, `/download`, download counters.
- A registration: `pluginId` (the `<id>` of `plugin.xml`), `kind` (`compiler-plugin`, `security-tool`, `security-adapter`), name,
  description, tags, homepage, and a source:
  - Maven: repository URL and `groupId:artifactId`; versions from `maven-metadata.xml`.
  - GitHub release: `owner/repo` and an asset pattern (`{id}-{version}.zip`).
- At registration and for every new version the marketplace downloads the artifact once and checks `plugin.xml` (id, kind) and the
  signature, and records per version the SHA-256, the key fingerprint, `minNabu` and `minJdk`. A version that fails is listed as such,
  not hidden.
- Owner: login with GitHub; for a GitHub source the owner must have access to the repository; a Maven source is confirmed by the key
  that signs it.
- Private repositories are not registered in the public marketplace: a project uses them through Maven coordinates.
- API: `GET /api/v1/plugins?kind=&search=&page=`, `GET /api/v1/plugins/{id}` (source, versions, hashes, keys),
  `POST /api/v1/plugins` (register, logged in), `POST /api/v1/plugins/{id}/refresh` (check for new versions). Reviews stay.
- The address of the marketplace: `[marketplace] url` in `~/.nabu/settings.toml`, `NABU_MARKETPLACE_URL`, default the public one.

## Steps (one pull request each)

1. `PluginRegistry`: the id fix, error reporting, a class loader per plugin, an explicit list of plugins per compilation.
2. Repository authentication in `build/resolve` (`~/.nabu/settings.toml`, environment variables).
3. `[plugins]` / `[plugin-management]` in `project.toml` and `module.toml`, resolving by Maven coordinates, signature check, `nabu.lock`.
4. Marketplace: register instead of storage, GitHub login, v1 API, version check.
5. Marketplace ids in `nabu build` and `nabu plugins ...`.
6. Maven plugin: `compilerPlugins`.
7. Nabu Secure: `security-tool` and the `OutputFormat` SPI.

## Open

- Plugin options (configuration per module) and how a plugin reads them.
- Whether the marketplace mirrors the files of a GitHub release, in case a release is deleted (the lock file has the hash, so a
  mirror cannot change what is built).
