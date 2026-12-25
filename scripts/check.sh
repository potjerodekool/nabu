#!/usr/bin/env bash
# What a pull request is checked on and can be run here: the unit tests of the modules of nabu, of the native backend and of
# native-image. The integration tests (they build native executables) and the workflows per system are not part of it.
#
#   bash scripts/check.sh            all
#   bash scripts/check.sh -o         offline; any argument goes to Maven
set -euo pipefail
cd "$(dirname "$0")/.."

mvn=mvn
if command -v mvnd >/dev/null 2>&1; then mvn=mvnd; fi

echo "== nabu and what it is made of (compiler, build, security, cli)"
"$mvn" -B install -pl cli -am -DskipITs -Dmaven.javadoc.skip=true "$@"

echo "== native backend and native-image (unit tests)"
"$mvn" -B test -pl native-image -am -Dmaven.javadoc.skip=true \
  "-Dtest=io.github.potjerodekool.nabu.compiler.backend.native_llvm.**.*Test,io.github.potjerodekool.nabu.backend.nativeimage.*Test,io.github.potjerodekool.nabu.nativeimage.*Test" \
  -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false "$@"

echo "== compiler daemon (unit tests; nothing else depends on it)"
"$mvn" -B test -pl nabu-daemon -am -Dmaven.javadoc.skip=true "-Dtest=io.github.potjerodekool.nabu.compiler.daemon.*Test" \
  -Dsurefire.failIfNoSpecifiedTests=false -DfailIfNoTests=false "$@"

echo "== all checks passed"
