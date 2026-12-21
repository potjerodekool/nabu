#!/bin/bash
# Phase 1 of docs/interpreter-parallel-threads.md: the interpreter without the lock between the threads (NABU_INTERP_PARALLEL=1) under
# ThreadSanitizer, on a test of runtime/jtest. Prints the number of races and a count per function pair.
# Usage: runtime/run-interp-tsan.sh [Test]   (default ParallelTest); needs gcc with -fsanitize=thread, a JDK, and the jdk classes
# of run-interp-jdk-tests.sh in $NABU_DEV_DIR/jdkclasses (that script leaves them in $TMPDIR/nabu-interp-jdk-tests/dev).
set -u
R="$(cd "$(dirname "$0")" && pwd)"
T="${1:-ParallelTest}"
O="${TMPDIR:-/tmp}/nabu-interp-tsan"; rm -rf "$O"; mkdir -p "$O/classes"
javac --release 17 -d "$O/classes" "$R/jtest/$T.java" || exit 1
DEV="${NABU_DEV_DIR:-${TMPDIR:-/tmp}/nabu-interp-jdk-tests/dev}"
gcc -w -O1 -g -fsanitize=thread -fno-strict-aliasing -DNABU_GC_NONE -I"$R" -o "$O/test_run" "$R/test_run.c" "$R/nabu_runtime.c" "$R/gc_none.c" \
    "$R/nabu_interpreter.c" "$R/nabu_classfile.c" "$R/test_stubs.c" -lpthread -ldl -lm || exit 1
(cd "$O" && NABU_DEV_DIR="$DEV" NABU_CLASSPATH="$O/classes" NABU_INTERP_PARALLEL=1 TSAN_OPTIONS="halt_on_error=0 history_size=4" \
    timeout "${TSAN_TIMEOUT:-120}" ./test_run "$O/classes/$T.class" "$T" > "$O/out.txt" 2>&1; echo "exit $?")
echo "races: $(grep -c 'WARNING: ThreadSanitizer' "$O/out.txt")"
grep -A3 'WARNING: ThreadSanitizer' "$O/out.txt" | grep -E '^ +#0 ' | sed -E 's/^ +#0 ([^ ]+) .*\/([^/ ]+:[0-9]+).*/\1 \2/' | sort | uniq -c | sort -rn | head -40
echo "full report: $O/out.txt"
