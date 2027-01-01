#!/bin/bash
# Stress test of the interpreter with the threads in parallel (the default): the thread tests run many times, several copies at once so that
# the machine is oversubscribed, with and without the JIT and with the collector. Every output must equal that of java.
# POSIX only. Needs the fixtures of run-interp-jdk-tests.sh (run it first; they stay in ${TMPDIR:-/tmp}/nabu-interp-jdk-tests).
# Usage: runtime/run-interp-stress.sh [rounds per test (default 20)] [copies at once (default 4)]
# STRESS_TESTS="A B" and STRESS_MODES="plain gc jit" narrow it down. The mode "gcs" (not run by default; slow) is the collector with a full
# collection at every STRESS_GC_EVERY-th allocation (default 20, NABU_GC_STRESS of gc_boehm.c).
set -u
R="$(cd "$(dirname "$0")" && pwd)"
O="${TMPDIR:-/tmp}/nabu-interp-jdk-tests"
ROUNDS="${1:-20}"; COPIES="${2:-4}"
[ -d "$O/classes" ] && [ -d "$O/dev" ] || { echo "run runtime/run-interp-jdk-tests.sh first (the fixtures are in $O)"; exit 1; }
export NABU_DEV_DIR="$O/dev" NABU_CLASSPATH="$O/classes:$O/lib.jar"
W="$O/stress"; rm -rf "$W"; mkdir -p "$W"
CF="-w -O2 -fno-strict-aliasing -I$R"
SRC="$R/test_run.c $R/nabu_runtime.c $R/nabu_interpreter.c $R/nabu_classfile.c $R/test_stubs.c"
gcc $CF -DNABU_GC_NONE -o "$W/run_plain" $SRC "$R/gc_none.c" -lpthread -ldl -lm || exit 1
gc_flags=$(pkg-config --cflags --libs bdw-gc 2>/dev/null || echo -lgc)
HAVE_GC=0
if printf '#include <gc.h>\nint main(void) { GC_init(); return 0; }\n' | gcc -x c - -o "$W/has_gc" $gc_flags 2>/dev/null; then
  gcc $CF -DNABU_GC_BOEHM -o "$W/run_gc" $SRC "$R/gc_boehm.c" $gc_flags -lpthread -ldl -lm || exit 1
  HAVE_GC=1
fi
JITLIB="$R/jit/target/release/libnabu_jit.so"
[ "$(uname)" == Darwin ] && JITLIB="$R/jit/target/release/libnabu_jit.dylib"
TESTS="${STRESS_TESTS:-ThreadsTest Threads2Test MonitorsTest ForkJoinTest ParallelTest JitThreadsTest StreamsTest ApiConcurrencyTest VirtualThreadsTest ProcessTest}"
fail=0
one() {   # one <binary> <test> <tag> <copy> : the output of one run in $W/out.<tag>.<test>.<copy>
  (cd "$O" && timeout 300 "$1" "$O/classes/$2.class" "$2" 2>&1 | sed 's/@[0-9a-f]*/@/g' > "$W/out.$3.$2.$4")
}
for t in $TESTS; do
  [ -f "$O/classes/$t.class" ] || continue
  (cd "$O" && java -Duser.language=en -Duser.country=US -cp classes "$t" 2>&1 | sed 's/@[0-9a-f]*/@/g' > "$W/ref.$t")
  modes="plain"
  [ "$HAVE_GC" = 1 ] && modes="$modes gc"
  [ -f "$JITLIB" ] && modes="$modes jit"
  for mode in ${STRESS_MODES:-$modes}; do
    bin="$W/run_plain"; { [ "$mode" = gc ] || [ "$mode" = gcs ]; } && bin="$W/run_gc"
    bad=0
    for r in $(seq 1 "$ROUNDS"); do
      for c in $(seq 1 "$COPIES"); do
        if [ "$mode" = jit ]; then NABU_JIT_LIB="$JITLIB" NABU_JIT_THRESHOLD=5 one "$bin" "$t" "$mode" "$c" & elif [ "$mode" = gcs ]; then NABU_GC_STRESS="${STRESS_GC_EVERY:-20}" one "$bin" "$t" "$mode" "$c" & else one "$bin" "$t" "$mode" "$c" & fi
      done
      wait
      for c in $(seq 1 "$COPIES"); do
        cmp -s "$W/out.$mode.$t.$c" "$W/ref.$t" || { bad=$((bad + 1)); cp "$W/out.$mode.$t.$c" "$W/bad.$mode.$t.$r.$c"; }
      done
    done
    total=$((ROUNDS * COPIES))
    if [ "$bad" = 0 ]; then echo "PASS $t ($mode): $total runs"; else echo "FAIL $t ($mode): $bad of $total runs differ (outputs in $W/bad.$mode.$t.*)"; fail=1; fi
  done
done
exit $fail
