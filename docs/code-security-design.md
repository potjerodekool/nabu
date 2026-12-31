# Nabu Secure phase 4: analysis of code and executables (design)

Status: **accepted** by the maintainer on 2026-12-30 (epic #231), with the decisions below. It follows
`docs/security-design.md`.

**Changed on 2026-12-30: no rule of its own.** The SQL rule of decision 4 was built (#452) and compared with Find Security Bugs and Semgrep. It was
precise within one method and found nothing when the query was built in another class, where the others did. Nabu therefore runs Find Security Bugs as
a tool of the catalog (`tools.sast`). Decisions 1 and 4 and step 2 are dropped, the module `security-code` is removed, and there is no
`analysis.code` setting: the tool falls under `analysis.sast`. Decisions 2 and 3 hold and are built. The text below is the design as it was accepted.

The comparison (small, SQL injection only; the cases within one class were written for the rule of Nabu, which favours it):

| | Own rule | Find Security Bugs 1.14.0 | Semgrep 1.190.0, all rules |
| --- | --- | --- | --- |
| Unsafe within one method (10) | 10 | 9 (10 with the `jakarta` sinks) | 10 |
| Through another method of the class (1) | 0 | 1 | 1 |
| Controller, service, repository, also through an interface (2) | 0 | 2 | 2 |
| False reports on safe code in one class (7) | 0 | 4 | 5 |
| False reports in the layers (1) | 0 | 1 | 1 |

## Goal

Phase 4 of the source document is "native and compiler security": AST/IR analysis, dataflow and taint, Clang, sanitizers, fuzzing, binary scanning and
hardening. The goal of this design is the part that Nabu can do better than a tool from the catalog, because it builds the program:

1. find a flow from untrusted input to a dangerous call in the code of the project, as part of the build;
2. say how a native executable that Nabu made is hardened, and let the release gate require it.

## What exists

| | State on `main` |
| --- | --- |
| Finding model | `SecurityFinding` with category `CODE`, a location (path, line), confidence and fingerprint; `AnalysisProvider`; SARIF. |
| External analyzers | Semgrep, Trivy and others through `tools.sast` and `analysis.sast`. They read sources, not what Nabu compiles. |
| Compiler IR | SSA, a dataflow engine (`backend/ir/dataflow`), nullness and interval analyses. Built from Nabu sources, and from class files for native builds. |
| Java sources | Compiled by `javac` in `nabu build`, so they have no IR unless it is made from the class files. |
| Build gate | Runs after dependency resolution and **before compilation**. |
| Native link | Linux executables are not position independent (`-no-pie`, chosen for start time and memory). No hardening option is set or checked for the linker. |

Two facts about the IR made from class files decide the design. It drops the line numbers (`BytecodeMethodLowering` skips `LineNumberNode`), and a call
is named `owner_method` without its descriptor, so overloads cannot be told apart. A finding needs a line, and a rule needs the exact method.

## Decision 1: analyse class files with ASM, not the compiler IR

`docs/security-design.md` ("Taint and dataflow") says: not before the compiler can give a usable IR. This proposal changes that.

- The analysis reads the class files of a module with the ASM tree API and its `Analyzer`, with an interpreter of its own that tracks which values come
  from a source. That keeps line numbers, exact owners, names and descriptors, and annotations of parameters.
- It works for whatever produced the class files (`javac`, the Nabu compiler), and later for a Maven or Gradle project.
- It lives in a new module `security-code` that depends on `security-api` and ASM only, so the core keeps no dependency on the compiler.

The alternative is to complete the IR path (line numbers, descriptors, annotations) and analyse NHIR. It shares the dataflow engine and would reach
further into Nabu's own languages, but it changes the native backend's input for the sake of a prototype. It can be taken later: the contract is the
`AnalysisProvider`, not the representation.

Not covered by either: code that exists only after a framework generated it at run time, and calls by reflection. The report says so.

## Decision 2: a second point for the gate

The build gate runs before compilation so that a blocked build leaves no output. A code analysis needs the compiled classes. Where it is part of a
build (`gates.build.full`, decision 3) it runs **after compilation and before packaging**, judged by the same `GateEngine` under `gates.build`. A
blocked build then leaves class files in `target`, but no jar and no executable. Nothing of the existing dependency gate moves.

## Decision 3: cheap checks in every build, expensive ones before a commit, in CI and at a release

`nabu build`, `test` and `run` are the commands of every day (there is no command that only compiles), so they have to stay fast. Today a build of a
project with a policy runs the whole build gate, **including the external tools** that `tools.sast`, `tools.secrets`, `tools.license-scan` and
`tools.dependency-scan` name. This changes that, for the tools as well as for the new code analysis.

| Check | `nabu build`, `test`, `run`, `native` | `nabu security analyze` (commit, CI) | release gate |
| --- | --- | --- | --- |
| Dependencies of `nabu.lock` (vulnerabilities, signatures) | yes | yes | yes |
| External tools | no | yes | yes |
| Code analysis | no | yes | yes |

- **Dependencies stay in the build.** The check is local, and a vulnerable library is best heard of when it is added. Its time has not been measured.
- `nabu security analyze` compiles what is needed, runs every analysis that the policy has on, and judges by `gates.build`. It exits 1 when that gate
  blocks (FAIL or INCOMPLETE of a mandatory gate). It is what a Git pre-commit hook and a CI job call.
- `gates.build.full = true` puts the expensive checks back in every build (default `false`). An organization policy that sets it is a floor: a lower
  layer cannot switch it off.
- **A build never looks more checked than it was:** when it leaves analyses out, it says which, and the report in `target/nabu/security` says so too.
- `analysis.code` (default `true` in a project with a policy) switches the code analysis itself off, like the other `analysis.*` settings.
- A pre-commit hook can be skipped (`git commit --no-verify`) and is not shared by Git itself, so the CI job is the check that counts. The
  documentation gets an example of both; Nabu installs no hook by itself.

**This changes existing behaviour.** A project that relies on `nabu build` to stop on a finding of a tool needs `gates.build.full = true`, or
`nabu security analyze` in CI. Nabu has had pre-releases only, so this is the time to do it.

## Decision 4: the first slice is one rule, measured (as decided in #230)

SQL built from request input.

- **Sources:** parameters annotated `@RequestParam`, `@PathVariable`, `@RequestBody` or `@RequestHeader` (Spring), `@QueryParam` and `@PathParam`
  (Jakarta REST); `HttpServletRequest.getParameter` and `getHeader`.
- **Sinks:** the query string of `java.sql.Statement.execute*`, `Connection.prepareStatement`, `EntityManager.createQuery` and `createNativeQuery`, and
  `JdbcTemplate`.
- **Propagation:** local variables, fields of the same method, `String` concatenation (also the `invokedynamic` form), `StringBuilder`, `String.format`.
- **Within one method** in the first step.
- **Findings:** category `CODE`, severity HIGH, confidence at most MEDIUM, location of the sink, the source named in the description. The fingerprint is
  made of rule, class, method and descriptor, and sink, not of the line number, so that an exception survives an edit above it.
- **Settings:** `analysis.code` and `gates.build.full` (decision 3). No tool is involved.
- **INCOMPLETE** when a class cannot be read or analysed, never a silent skip. "No flow found" is never reported as "safe": the report names the rules,
  the number of methods analysed and that flows between methods are not followed.

**Expect few real findings from this step.** A typical Spring application passes input from a controller through a service to a repository, and an
analysis of one method does not follow that. The step proves the plumbing (classes, lines, gate, report, exceptions) and the cost in time.

Done when: a test project with vulnerable and safe variants gives the expected findings and no others; the petstore is analysed and every finding
judged by hand; the added build time is measured.

## Step 2: across methods

Summaries per method (which parameters reach a sink or the return value), computed bottom-up over the call graph of the module, with calls through an
interface resolved to the implementations in the module. This is what makes the rule useful, and its precision decides whether the confidence may rise
and whether more rules are worth it (command execution, path traversal, redirect, deserialization). Libraries are not analysed; a list of methods that
pass input through is data next to the rules.

## Step 3: hardening of native executables

A check that reads the executable (ELF first, then Mach-O and PE) and reports position independence, non-executable stack, RELRO and immediate binding,
and stack protectors. It reports what **is**; it does not change how Nabu links.

- Findings of category `CONFIGURATION`; in the release gate `gates.release.require-hardening = [...]` names what must be there.
- A property that cannot be determined is INCOMPLETE.
- Changing the link (RELRO, stack protector in generated code, PIE) is a separate decision with its own measurement of start time and size. `-no-pie`
  on Linux was chosen on a measurement, and a policy that requires PIE has `-Dnabu.link.pie=true`.

What current executables have has not been measured; that is the first thing this step does.

**Built on 2026-12-30 (#448)** with `checksec` from the catalog instead of a reader of its own, for ELF only. Measured on a small program (Linux
x86-64): NX yes, PIE no, RELRO partial, a canary in 214 of 13225 functions, no CFI, symbols kept. Start time, median of 200: 18.4 ms as it is, 18.4 ms
with `LD_BIND_NOW` (what full RELRO costs), 19.5 ms as a PIE (13.5 MB instead of 11.8 MB).

## Left out of phase 4

- **Clang analyses and sanitizers:** a Nabu project compiles no C or C++ of its own. For projects that do, they are tools for the catalog.
- **Fuzzing:** long runs do not belong in a build gate. Testing Nabu's own compiler with random programs is #376.
- **Binary scanning for known vulnerabilities:** the SBOM and OSV already cover what `nabu.lock` names; Syft was compared and not built (#389).

## Decided (2026-12-30)

1. ASM on class files, not first the IR path.
2. `analysis.code` is a setting of its own, not part of `analysis.sast`.
3. Summaries across methods come before the hardening check.
4. SQL injection is the first rule.
5. External tools and the code analysis are not part of an ordinary build (decision 3).

## Order and issues

One issue each: the build gate without the expensive checks and `nabu security analyze`; module and class reader; the code analysis setting and gate point; the SQL rule with its test project; the petstore measurement; summaries
across methods; the hardening check.
