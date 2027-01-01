---
layout: page
title: Nabu Secure
---

<p>
    Nabu Secure is the security part of the Nabu build and command line. It makes a list of the components of a module (an SBOM), matches them against vulnerability data
    <b>offline</b>, runs checks on the code and the project, and decides in a <b>gate</b> whether a build or a release may go on. It can also install and run external security tools
    (Gitleaks, OSV-Scanner, Semgrep, Trivy, Hadolint, Dependency-Check) from a signed catalog, with their hashes checked and without trusting what they print.
</p>
<p>
    One rule runs through all of it: <b>a check that could not be done is never a pass.</b> Missing vulnerability data, a tool that did not start, a changed installation, an output that cannot be
    read: the result is <code>INCOMPLETE</code> and a gate treats that as not passed. The full design, with the reason for every decision, is in
    <a href="https://github.com/potjerodekool/nabu/blob/main/docs/security-design.md">docs/security-design.md</a>.
</p>

<h2>Quick start</h2>
<pre>
nabu security config effective          # the settings that apply, each with the file and line it comes from
nabu security sbom                      # CycloneDX SBOM of a module, made from nabu.lock
nabu security update                    # fetch the OSV data of Maven (the only step that needs the network)
nabu security update --kev              # also the CISA list of actively exploited vulnerabilities
nabu security scan                      # match the components against that data, offline
nabu security scan --sbom release.json  # a stored SBOM, without the project
nabu security gate build --sbom release.json   # the same, judged by the policy: exit code 1 when it blocks
nabu security scan --lock Cargo.lock    # a lock file of another build tool
nabu security vex                       # CycloneDX VEX from the statements in nabu.vex.toml
nabu security vex --sbom release.json   # the same for a stored SBOM
nabu security sign app.jar --cosign ~/keys/cosign.key   # app.jar.sigstore.json, checked with cosign verify-blob; nothing is published
nabu security sign app.jar --cosign hashivault://release # the same with a key in a KMS, which never leaves it
nabu security analyze                   # build, then run the whole build gate: for a commit and CI
nabu security gate build                # run the build gate on its own, without building
nabu security status                    # the result of the last gate
</pre>

<h3>A key in a KMS</h3>

<p><code>--cosign</code> also takes a reference to a key in a key management service that Cosign has built in. The key is made and kept there; Cosign asks the service to sign. Each kind of reference gets its own variables of
your environment and no others:</p>
<pre>
awskms://...      AWS_ACCESS_KEY_ID, AWS_SECRET_ACCESS_KEY, AWS_SESSION_TOKEN, AWS_PROFILE, AWS_REGION, AWS_SHARED_CREDENTIALS_FILE, ...
gcpkms://...      GOOGLE_APPLICATION_CREDENTIALS
azurekms://...    AZURE_TENANT_ID, AZURE_CLIENT_ID, AZURE_CLIENT_SECRET, AZURE_FEDERATED_TOKEN_FILE, AZURE_CONFIG_DIR, ...
hashivault://...  VAULT_ADDR, VAULT_TOKEN, VAULT_NAMESPACE, VAULT_CACERT, ...
</pre>
<p>Cosign runs with an empty home directory, so a login that is kept in a file (<code>~/.vault-token</code>, <code>~/.aws</code>, the login of <code>gcloud</code>) is only found when its variable says where it is. Give the one who
checks the signature the public key (<code>cosign public-key --key &lt;reference&gt;</code>). This makes a Cosign signature: <code>nabu security verify</code> and the deployment gate read Nabu signatures only.
Tried against a Vault in development mode; not against AWS, Google Cloud or Azure.</p>

<h2>Gates</h2>
<p>
    A gate runs at a phase: <code>development</code>, <code>build</code>, <code>release</code> or <code>deployment</code>. It collects the findings of the analyses that the policy switches on, applies the
    exceptions, and blocks if a finding has a severity that the policy says blocks (<code>block-on</code>) or if a mandatory analysis is incomplete. Exit code 1 means it blocks.
    A finding has a rule, a category (vulnerability, code, secret, license, configuration, supply chain), a severity, a location and a fingerprint that stays the same for the same finding.
</p>

<h2>Policy</h2>
<p>There are four layers, from weak to strong: Nabu's defaults, the organization policy, the project policy and the developer's preferences.
    <b>A lower layer can make a rule stricter and never weaker</b>: it can switch an analysis on, block more, shorten a limit; it cannot do the opposite. The error names both values and both files.</p>
<ul>
    <li>Organization: <code>~/.nabu/org-policy.toml</code>, or the file named by <code>NABU_SECURITY_POLICY</code> (<code>format = 1</code>).</li>
    <li>Project: the <code>[security]</code> table of <code>project.toml</code>.</li>
    <li>Developer: <code>~/.nabu/security.toml</code>.</li>
</ul>
<pre>
[security]
profile = "strict"                       # basic, standard or strict

[security.analysis]
sast = true
secrets = true
dependency-scan = true

[security.gates.build]
block-on = ["CRITICAL", "HIGH", "MEDIUM"]
</pre>
<p>
    Other settings: <code>analysis.license-scan</code> and <code>analysis.sbom</code>, <code>gates.&lt;phase&gt;.mandatory</code>, <code>gates.release.require-sbom</code> and
    <code>require-signature</code>, <code>vulnerability-data.max-age-days</code>, <code>exception-policy.{max-days,approver-roles}</code>, and for the tools <code>tools.offline</code>,
    <code>tools.dependency-scan</code>, <code>tools.sast</code>, <code>tools.secrets</code>, <code>tools.license-scan</code>, <code>tools.config.&lt;id&gt;</code>, <code>tools.require-pinned</code>,
    <code>tools.require-signed-config</code>, <code>tools.resolve-transitive</code>, <code>tools.publisher-keys</code>, <code>tools.adapter-keys</code> and <code>tools.revocation-max-age-days</code>.
    An unknown key is an error with its line number.
</p>
<p>
    <b>Exceptions</b> are <code>[[security.exceptions]]</code> with the <code>fingerprint</code> of one finding (no wildcards), a <code>reason</code>, an <code>owner</code>, a <code>scope</code>
    (<code>project</code> or <code>module:&lt;name&gt;</code>), an <code>expires</code> date and <code>approved-by</code>. An expired or too long exception is not applied and is reported, so the gate can fail on it.
    <b>Credentials</b> are never written in a file: a setting is a reference (<code>env:NAME</code> or <code>keychain:NAME</code>), and a literal secret is refused.
</p>

<h2>The deployment gate</h2>

<p>Where the files are rolled out, without the project: <code>nabu security gate deployment --artifacts release/</code>. The directory holds the files and what the release left with them:
the SBOM of each module (<code>&lt;module&gt;.cdx.json</code>), the provenance (<code>&lt;module&gt;.provenance.json</code>) and the signatures (<code>&lt;file&gt;.nabu-sig</code>, also of the SBOM and provenance).</p>
<ul>
    <li>Every file has a signature of a key in <code>signing.trusted-keys</code> of the policy. A link in the directory is refused.</li>
    <li>Every file to roll out is described by an SBOM, which is matched against the vulnerability data of that moment.</li>
    <li>A file that a provenance names has the hash that it says; <code>require-provenance</code> asks for one for every file.</li>
</ul>
<pre>
[security.signing]
trusted-keys = ["ed25519:..."]

[security.gates.deployment]
require-signature = true     # the default
require-sbom = true          # the default
require-provenance = false   # the default
</pre>
<p>Exit code 1 when it blocks. The policy is that of <code>--project</code> (or the current directory), the organization and you; without any the defaults apply, and then nothing is accepted,
as no key is trusted. Only Nabu signatures are read (not those of Cosign), and the environment that is deployed to is not looked at.</p>

<h3>Kubernetes manifests</h3>

<p><code>nabu security gate deployment --manifests k8s/</code> (with or without <code>--artifacts</code>) checks the manifests that are applied. Every image of a container, wherever a pod is described, must be named by its
digest (<code>name@sha256:...</code>), as a tag can be moved after the release was checked. Configuration mistakes are found by the tools that the policy names, which run on the manifests:</p>
<pre>
[security.tools]
manifests = ["trivy"]        # or "checkov"; install them first: nabu security tools install trivy

[security.gates.deployment]
require-image-digest = true  # the default
</pre>
<p>A Helm chart or another template has to be rendered first (<code>helm template ... &gt; k8s/app.yaml</code>); a file that cannot be read makes the result incomplete, and so do manifests without any image.
The images themselves are not checked, not their signatures and not what is in them, and the cluster is not looked at: an admission controller such as Kyverno does that.</p>

<h2>The organization policy in CI</h2>

<p><code>NABU_SECURITY_POLICY</code> is the <b>path</b> of a file; CI puts the file there. Keep it outside the repositories that it rules, for example in a policy repository that the workflow checks out, so that a change is reviewed and has a history:</p>

<pre>
- uses: actions/checkout@v5
  with:
    repository: your-organization/security-policy   # needs a token if it is private
    path: .security-policy
- run: echo "NABU_SECURITY_POLICY=$GITHUB_WORKSPACE/.security-policy/org-policy.toml" &gt;&gt; "$GITHUB_ENV"
</pre>

<p>A small policy also fits in an organization variable:</p>

<pre>
- env:
    POLICY: ${{ vars.NABU_ORG_POLICY }}
  run: |
    printf '%s\n' "$POLICY" &gt; "$RUNNER_TEMP/org-policy.toml"
    echo "NABU_SECURITY_POLICY=$RUNNER_TEMP/org-policy.toml" &gt;&gt; "$GITHUB_ENV"
</pre>

<p>A file that is named and not there, or that is empty (a variable that does not exist), stops Nabu with an error. But who may change the workflow of a repository can take these steps out: where that matters, enforce them from outside the repository, for example with a workflow that the organization requires.</p>

<h2>Tools and output readers from a plugin</h2>
<p>A plugin of <code>[plugins]</code> in <code>project.toml</code> can bring Nabu Secure a tool, a reader for the output of a tool, or both:</p>
<ul>
    <li>A <b>tool</b>: a file <code>security-tool.toml</code> in the jar, with <code>[[tool]]</code> definitions in the format of the catalog. It is data only. A tool that
        writes <code>sarif</code> or <code>nabu-findings</code> needs nothing else.</li>
    <li>A <b>reader</b>: a class that implements <code>io.github.potjerodekool.nabu.security.OutputFormat</code> (module <code>nabu-security-api</code>), announced in
        <code>plugin.xml</code> and named by a tool as its <code>output-format</code>. The built in formats cannot be replaced.</li>
</ul>
<pre>
&lt;plugin&gt;
    &lt;id&gt;com.acme.scanner&lt;/id&gt;
    &lt;extensions&gt;
        &lt;security-output-format name="acme-json" implementationClass="com.acme.AcmeReader"/&gt;
    &lt;/extensions&gt;
&lt;/plugin&gt;
</pre>
<p>Run <code>nabu build</code> first: it downloads the plugins and writes them to <code>nabu.lock</code>. Then the tools are listed and installed as those of the catalog
    (<code>nabu security tools list</code>, <code>install &lt;id&gt;</code>), and the policy runs them when it names them (<code>tools.sast</code> and the others), in <code>nabu security analyze</code> and the gates. A tool of the
    catalog goes before a tool of a plugin with the same id.</p>
<ul>
    <li>A jar is used only when its signature holds, as for a compiler plugin.</li>
    <li>A tool of a plugin is <b>unverified</b> (it needs isolation and <code>--accept-unverified</code>) unless the <b>policy</b> names the key that signed the plugin:
        <code>[[security.dependencies.signature-keys]]</code> for a Maven plugin, <code>signing.trusted-keys</code> or <code>tools.publisher-keys</code> for a GitHub release.
        Then it is verified. The key that <code>nabu.lock</code> trusted on first use is not enough for that.</li>
    <li>A reader runs inside Nabu. <code>tools.adapter-keys</code> limits the keys (fingerprint or Nabu key) that may sign one; the libraries it uses must then be signed by one
        of those keys too. A native <code>nabu</code> cannot load a reader.</li>
    <li>A module whose plugins are only for Nabu Secure is compiled as without plugins.</li>
</ul>

<h2>SBOM, vulnerabilities and provenance</h2>
<ul>
    <li><code>nabu security fix</code>: shows the lowest versions that are not vulnerable as a diff; <code>--apply</code> writes them, builds and tests, and leaves the change uncommitted.</li>
    <li><code>nabu security audit verify</code>: every gate run, used exception, tool install and signature is in a hash-chained log in <code>~/.nabu/security/audit.jsonl</code>; this checks the chain.</li>
    <li><code>nabu security sbom [--native]</code>: the CycloneDX SBOM of a module from <code>nabu.lock</code>; <code>--native</code> adds what is linked into an executable, <code>--format spdx</code> writes SPDX 2.3 instead.</li>
    <li><code>nabu security update</code> and <code>scan</code>: the OSV data of Maven is fetched once and the scan is offline. Data that is missing or older than <code>max-age-days</code> makes the result incomplete.</li>
    <li>Lock files of other build tools: <code>nabu security scan --lock</code> reads <code>package-lock.json</code> (and <code>npm-shrinkwrap.json</code>), <code>Cargo.lock</code>, <code>gradle.lockfile</code>,
        <code>pom.xml</code>, <code>go.mod</code>, <code>poetry.lock</code>, <code>uv.lock</code> and <code>requirements*.txt</code>, without running those tools. Fetch the data first, for example
        <code>nabu security update --ecosystem npm --ecosystem pypi</code> (<code>maven</code>, <code>npm</code>, <code>crates.io</code>, <code>pypi</code>, <code>go</code>; the data of npm is large, about 260 MB on disk); after that a plain
        <code>update</code> refreshes it too. The result is incomplete for a package from git, a file or another registry, for a <code>pom.xml</code> (only what it declares), and for a
        <code>requirements.txt</code> without a hash on every line. The standard library of Go is not checked. The scan reports; to block CI on it, run the gate:
        <code>nabu security gate build --lock Cargo.lock</code> (give <code>--lock</code> once per file). It judges by the same policy, exceptions (scope <code>project</code>) and audit log as
        for a Nabu project, exit code 1 when it blocks; without any policy the defaults apply. An incomplete result blocks a mandatory gate, so a <code>pom.xml</code> always does.</li>
    <li>Advisories of a vendor, or your own: <code>nabu security update --source acme --url https://...</code> (or <code>--from</code> a file, directory or zip), in the
        <a href="https://ossf.github.io/osv-schema/">OSV format</a>. They are kept beside the data of OSV and matched with it, a plain <code>update</code> downloads them again, and
        they count for the age of the data. <code>--remove-source acme</code> takes them out.</li>
    <li>Actively exploited vulnerabilities: after <code>update --kev</code>, a finding in the CISA KEV catalog is marked, and <code>block-exploited = true</code> under
        <code>[security.gates.&lt;phase&gt;]</code> blocks on it whatever its severity. A vulnerability that is not on the list may be exploited too.</li>
    <li>Keep the SBOM of a release with the released files and sign it; <code>nabu security scan --sbom</code> reports on it later against the data of that day, and
        <code>nabu security gate build --sbom</code> judges it (see <a href="#watching-releases">watching releases</a>).</li>
    <li><code>nabu security provenance</code>: a provenance file for a module; <code>keygen</code>, <code>sign</code> and <code>verify</code> make and check Ed25519 signatures (<code>.nabu-sig</code>).
        The private key stays outside the project; a signing key is read from an environment variable or a key file, never from the policy.</li>
</ul>

<h2 id="watching-releases">Watching releases</h2>

<p>An advisory can appear after a release. No server is needed to notice: a scheduled job that judges the SBOMs of what was released, and fails when one of them no longer passes. <code>gate build --sbom</code> (once per file) uses the
same policy, exceptions (scope <code>project</code>) and audit log as the other gates. A signature next to an SBOM (<code>.nabu-sig</code>) that does not verify fails the gate; an SBOM without one is accepted.
A vulnerability that you accepted goes in an exception of the policy, with its expiry date. This option is in Nabu after <code>0.1.0-rc8</code>.</p>

<pre>
name: Watch releases
on:
  schedule:
    - cron: '0 6 * * *'
  workflow_dispatch:
permissions:
  contents: read
jobs:
  watch:
    runs-on: ubuntu-latest
    env:
      NABU_VERSION: '...'          # a release that has gate build --sbom
    steps:
      - uses: actions/checkout@v5  # project.toml: the policy and the exceptions
      - uses: actions/setup-java@v5
        with:
          distribution: temurin
          java-version: '25'
      - name: Install Nabu
        run: |
          curl -fsSL "https://github.com/potjerodekool/nabu/releases/download/v$NABU_VERSION/install.sh" | sh -s -- --version "$NABU_VERSION" --no-modify-path
          echo "$HOME/.nabu/bin" &gt;&gt; "$GITHUB_PATH"
      - name: SBOMs of the latest release
        env:
          GH_TOKEN: ${{ github.token }}
        run: gh release download --pattern '*.cdx.json*' --dir sboms
      - name: Judge them against the advisories of today
        run: |
          nabu security update --kev
          args=()
          for file in sboms/*.cdx.json; do args+=(--sbom "$file"); done
          nabu security gate build "${args[@]}"
</pre>

<p>This takes the SBOMs that the release has as files (<code>nabu security sbom</code> writes one to <code>target/nabu/security/</code>); without any, the job fails. <code>update</code> fetches the data of Maven; add
<code>--ecosystem</code> for what else the SBOMs list.</p>

<h2>What an ordinary build checks</h2>
<p><code>nabu build</code>, <code>test</code>, <code>run</code> and <code>native</code> check the dependencies of <code>nabu.lock</code> and do not run the external tools, so that they stay fast; the
    build says which it left out. <code>nabu security analyze</code> builds and then runs everything: call it from a Git pre-commit hook (<code>.git/hooks/pre-commit</code> with the line
    <code>exec nabu security analyze</code>) and as a step of your CI. A hook can be skipped, so CI is the check that counts. <code>gates.build.full = true</code> runs the tools
    in every build again, after compiling and before anything is done with the jars (a build that the gate blocks leaves no jar); an organization that sets it cannot be overruled by a project.</p>

<h2>External tools</h2>
<p>
    <code>nabu security tools</code> installs tools from a <b>catalog</b> into <code>~/.nabu/tools</code>. Every download is checked against the SHA-256 (and size) in the catalog before anything is unpacked,
    and the catalog is signed: a catalog without a valid signature of a trusted key makes every tool in it <i>unverified</i>, whatever it says about itself.
</p>
<table>
    <tr><th>Tool</th><th>Finds</th><th>Notes</th></tr>
    <tr><td>Gitleaks</td><td>secrets in files</td><td>the result is redacted; SARIF</td></tr>
    <tr><td>OSV-Scanner</td><td>known vulnerabilities in lock files</td><td>needs the network (api.osv.dev), so a gate runs it only when <code>tools.offline = false</code>; with <code>tools.resolve-transitive = false</code> it checks only what a <code>pom.xml</code> names, which multi-module projects with unpublished modules need</td></tr>
    <tr><td>Semgrep</td><td>code problems by rules</td><td>needs a rules file from the policy (<code>tools.config.semgrep</code>); a Python bundle of 83 wheels</td></tr>
    <tr><td>Find Security Bugs</td><td>security bugs in compiled classes, such as SQL injection</td><td>SpotBugs with the Find Security Bugs plugin; needs a Java on the machine and a built project; see below</td></tr>
    <tr><td>checksec</td><td>how ELF executables are hardened</td><td>used by the release gate when the policy names <code>require-hardening</code>; see below</td></tr>
    <tr><td>Trivy</td><td>secrets and misconfigurations</td><td>no vulnerability scan (that needs a database from the network)</td></tr>
    <tr><td>Hadolint</td><td>Dockerfile problems</td><td>reads the Dockerfiles of the project (<code>Dockerfile</code>, <code>Dockerfile.*</code>, <code>*.dockerfile</code>, <code>Containerfile</code>)</td></tr>
</table>
<pre>
nabu security tools list                          # what the catalog offers and what is installed
nabu security tools install gitleaks              # download, check, unpack, health check
nabu security tools run gitleaks                  # show what one tool finds
nabu security tools check [id]                    # the installation is still what was installed
nabu security tools pin                           # write the installed versions to nabu.tools.lock of the project
nabu security tools update | uninstall &lt;id&gt; | catalog
</pre>
<p>What is checked, so that a tool that was changed after it was installed is not run:</p>
<ul>
    <li>the hash of the executable <b>and of every file</b> under the install directory (a changed, added or removed file makes the tool incomplete and it is not started; the message names the first differences);</li>
    <li>a revocation list in the signed catalog (a revoked tool is not run) and revoked signing keys (<code>signing.revoked-keys</code>);</li>
    <li><code>nabu.tools.lock</code>: the version and hash that a project pinned, with <code>tools.require-pinned</code> to demand it, and a signed configuration with <code>tools.require-signed-config</code>.</li>
</ul>
<p>
    <b>Trust.</b> The signature of the catalog sets the most trust a tool can have: <i>official</i> (the release key of Nabu), <i>verified</i> (a publisher in the keyring with a review) or <i>unverified</i>.
    An unverified tool is installed only with <code>--accept-unverified &lt;sha256&gt;</code> and is started only in a runtime that isolates it. The keyring of community publishers is empty for now;
    <a href="https://github.com/potjerodekool/nabu/blob/main/docs/publisher-review.md">how a publisher is reviewed</a>.
</p>
<p>
    <b>The output of a tool is untrusted.</b> It is read by an adapter for its format (<code>sarif</code>, <code>nabu-findings</code>, <code>semgrep-json</code>, <code>trivy-json</code>, <code>hadolint-json</code>): texts are
    cleaned and limited, paths made relative, what a secret matched is not kept, and an output that cannot be read is incomplete, never a pass.
</p>

<h2>Find Security Bugs</h2>
<pre>
nabu security tools install findsecbugs

[security.tools]                       # in project.toml
sast = ["findsecbugs"]

[security.gates.build]
block-on = ["critical", "high", "medium"]
</pre>
<ul>
    <li><b>Its SQL injection findings are MEDIUM</b>, and a gate blocks on critical and high unless the policy says otherwise (<code>block-on</code>). Without that line they are reported and block nothing.</li>
    <li>It reports a query that is built from a string that is not constant, also when the string cannot hold input of a user. That finds a mistake across classes and layers, and it gives false reports: accept those with an exception.</li>
    <li>It reads the classes of every module and the jars of <code>nabu.lock</code>. A module with sources and no classes, or a class that cannot be found, makes the run incomplete.</li>
    <li>It reports medium and high priority. The plugin knows the queries of <code>javax.persistence</code>; Nabu adds those of <code>jakarta.persistence</code>. Other parts of the plugin have not been checked for <code>jakarta</code>.</li>
    <li>It does not run in a container runtime.</li>
</ul>

<h2>Hardening of native executables</h2>
<pre>
nabu security tools install checksec

[security.gates.release]
require-hardening = ["relro", "nx"]    # pie, relro (full), nx, canary, no-rpath
</pre>
<ul>
    <li>The release gate runs checksec on <code>target/nabu/native/&lt;module&gt;</code> and fails when a property that is named is missing. A project cannot take out a property that the organization names.</li>
    <li>It reads ELF only: for a Windows or macOS executable the gate is incomplete. It is also incomplete when a module with native settings has no executable, or when there is none at all.</li>
    <li>It does not notice an executable that is older than its classes: run <code>nabu native</code> first.</li>
    <li><code>canary</code> is met when any function is protected, which in a Nabu executable means the C runtime and not necessarily the compiled code.</li>
    <li>A Nabu executable on Linux is <b>not</b> position independent by default (<code>-Dnabu.link.pie=true</code> links one that is).</li>
</ul>

<h2>Where a tool runs</h2>
<p>
    By default a tool is a process on your machine, with only the environment variables its definition names, a time limit and a limit on its output. That is not isolation. For isolation set
    <code>NABU_TOOLS_RUNTIME=docker</code> or <code>podman</code> and name an image <b>by digest</b> in <code>NABU_TOOLS_IMAGE</code> (a tag is refused; use the digest of the platform manifest, not of an index).
    The tool then runs with no network (unless its definition needs one), a read-only root, no capabilities, <code>no-new-privileges</code>, limits on processes and memory, its install directory and the inputs read-only,
    one writable output directory, and as a user that is not root. Tested with Docker Desktop and with rootless Podman. A tool for another platform than the machine does not start in a Linux container, Semgrep needs
    <code>ca-certificates</code> in the image, and the paths in the findings of a tool in a container are the paths inside it.
</p>

<h2>For authors of a catalog</h2>
<p>
    A catalog entry has no script. It has the arguments of the command with these placeholders only: <code>{input}</code> (the project), <code>{output}</code> (a result file), <code>{config}</code> (the configuration of the policy)
    <code>{files}</code>, a whole argument that becomes the files of the project that match <code>file-types</code> (names such as <code>Dockerfile</code> or <code>*.dockerfile</code>; no link is followed, <code>.git</code> is
    skipped, more than 200 files is incomplete), and <code>{artifacts}</code>, a whole argument that becomes the jars that <code>nabu.lock</code> names (found in <code>~/.nabu/repository</code>; a jar that is missing or not the one
    of the lock makes the run incomplete) and <code>{data}</code>, the directory of the data that a tool keeps between runs (a vulnerability database): it is refreshed only by
    <code>nabu security tools update-data &lt;id&gt;</code>, the one step with the network, with a key taken from an environment variable that the catalog names; a run on missing or old data is incomplete. Every artifact has a <code>sha256</code>. <code>security-catalog/tools/</code> has scripts that compare the hashes with what the publisher published (<code>check_provenance.py</code>)
    and verify by the method that a tool declares (<code>verify_provenance.py</code>: checksums, SLSA, GitHub attestation, PGP or the attestations of PyPI). Of a Python tool not every wheel has an attestation: <code>tools list</code> says how many are signed.
</p>

<h2>Not done</h2>
<ul>
    <li>A first reviewed publisher in the keyring.</li>
    <li>The real Semgrep has not been run with Podman on macOS or Windows, and Podman has not been tried on a Mac with Apple silicon.</li>
    <li>The tools that were added most recently (Semgrep, Trivy, Hadolint), the check of every installed file and the container runtime reach users with the first Nabu release after them.</li>
</ul>
