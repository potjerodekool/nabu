#!/bin/bash
# Windows (MinGW gcc, Git Bash): the interpreter with the vendored Boehm collector runs the virtual thread test on fibers and the
# output is that of java. The other interpreter tests are POSIX only (dlfcn). Usage: runtime/run-interp-win-vthreads.sh
set -u
R="$(cd "$(dirname "$0")" && pwd)"
O="${TMPDIR:-/tmp}/nabu-interp-win"; rm -rf "$O"; mkdir -p "$O/classes" "$O/dev/jdkclasses/classes"
javac --release 21 -d "$O/classes" "$R"/jtest21/VirtualThreadsTest.java "$R"/jtest21/LocaleTest.java || exit 1
javac --release 17 -d "$O/classes" "$R"/jtest/PipeAvailableTest.java "$R"/jtest/WinProcessTest.java "$R"/jtest/SunMiscUnsafeTest.java "$R"/jtest/Jit*Test.java "$R"/jtest/ManyThreadsTest.java "$R"/jtest/StackOverflowTest.java "$R"/jtest/DeflaterTest.java "$R"/jtest/NetSelectorTest.java || exit 1
JH="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
jimage extract --dir "$O/x" --include 'regex:/java.base/.*' "$JH/lib/modules" || exit 1
cp -r "$O"/x/java.base/* "$O/dev/jdkclasses/classes/"
jimage extract --dir "$O/xu" --include 'regex:/jdk.unsupported/.*' "$JH/lib/modules" && cp -r "$O"/xu/jdk.unsupported/* "$O/dev/jdkclasses/classes/"   # sun.misc.Unsafe
jimage extract --dir "$O/xl" --include 'regex:/jdk.localedata/sun/.*' "$JH/lib/modules" && cp -r "$O"/xl/jdk.localedata/sun "$O/dev/jdkclasses/classes/"   # the locale data of other languages than English (LocaleTest)
gcc -w -O1 -fno-strict-aliasing -DNABU_GC_BOEHM -DNABU_VENDORED_GC -I"$R/bdwgc/include" -I"$R/bdwgc/include/gc" -I"$R" \
    -o "$O/test_run.exe" "$R/test_run.c" "$R/nabu_runtime.c" "$R/gc_boehm.c" "$R/gc_bdwgc.c" "$R/nabu_interpreter.c" \
    "$R/nabu_classfile.c" "$R/test_stubs.c" -lws2_32 -lbcrypt -lm -Wl,--stack,67108864 || exit 1
D="$(cygpath -m "$O")"
out_n=$(cd "$O" && NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 300 ./test_run.exe "$D/classes/VirtualThreadsTest.class" VirtualThreadsTest 2>&1 | tr -d '\r')
out_j=$(cd "$O" && java -cp classes VirtualThreadsTest 2>&1 | tr -d '\r')
if [ "$out_n" == "$out_j" ]; then echo "PASS VirtualThreadsTest on fibers"; else echo "FAIL VirtualThreadsTest on fibers"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
# available() of a pipe on standard input (PeekNamedPipe): the same as java
out_n=$(cd "$O" && echo "hello pipe" | NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 60 ./test_run.exe "$D/classes/PipeAvailableTest.class" PipeAvailableTest 2>&1 | tr -d '\r')
out_j=$(cd "$O" && echo "hello pipe" | java -cp classes PipeAvailableTest 2>&1 | tr -d '\r')
if [ "$out_n" == "$out_j" ]; then echo "PASS PipeAvailableTest on Windows"; else echo "FAIL PipeAvailableTest on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
# processes on Windows (CreateProcess with pipes): the same as java
out_n=$(cd "$O" && NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 120 ./test_run.exe "$D/classes/WinProcessTest.class" WinProcessTest 2>&1 | tr -d '\r')
out_j=$(cd "$O" && java -cp classes WinProcessTest 2>&1 | tr -d '\r')
if [ "$out_n" == "$out_j" ]; then echo "PASS WinProcessTest on Windows"; else echo "FAIL WinProcessTest on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
out_n=$(cd "$O" && NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 120 ./test_run.exe "$D/classes/SunMiscUnsafeTest.class" SunMiscUnsafeTest 2>&1 | tr -d '\r' | grep -v "WARNING\|warning")
out_j=$(cd "$O" && java -cp classes SunMiscUnsafeTest 2>&1 | tr -d '\r' | grep -v "WARNING\|warning")
if [ "$out_n" == "$out_j" ]; then echo "PASS SunMiscUnsafeTest on Windows"; else echo "FAIL SunMiscUnsafeTest on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
# deep recursion on the main thread (a Windows program has the stack its file says: the exe is linked with 64 MB) and the StackOverflowError
out_n=$(cd "$O" && NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 120 ./test_run.exe "$D/classes/StackOverflowTest.class" StackOverflowTest 2>&1 | tr -d '\r')
out_j=$(cd "$O" && java -cp classes StackOverflowTest 2>&1 | tr -d '\r')
if [ "$out_n" == "$out_j" ]; then echo "PASS StackOverflowTest on Windows"; else echo "FAIL StackOverflowTest on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
# the formats of other locales (French, German, Japanese: jdk.localedata); java as the runtime is: English, UTF-8 on standard output
out_n=$(cd "$O" && NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 120 ./test_run.exe "$D/classes/LocaleTest.class" LocaleTest 2>&1 | tr -d '\r')
export NABU_SYSPROPS="user.language=en|user.country=US"   # the expected output is English, whatever the language of the machine
out_j=$(cd "$O" && java -Duser.language=en -Duser.country=US -Dstdout.encoding=UTF-8 -cp classes LocaleTest 2>&1 | tr -d '\r')
if [ "$out_n" == "$out_j" ]; then echo "PASS LocaleTest on Windows"; else echo "FAIL LocaleTest on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
# sockets, the selector of the JDK on Windows (WEPoll) and the wakeup of a selector
out_n=$(cd "$O" && NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 120 ./test_run.exe "$D/classes/NetSelectorTest.class" NetSelectorTest 2>&1 | tr -d '\r')
out_j=$(cd "$O" && java -cp classes NetSelectorTest 2>&1 | tr -d '\r')
if [ "$out_n" == "$out_j" ]; then echo "PASS NetSelectorTest on Windows"; else echo "FAIL NetSelectorTest on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
# Deflater on the zlib1.dll of the toolchain (there is none in a Windows system: the constructor throws then)
if [ -f "$(dirname "$(command -v gcc)")/zlib1.dll" ]; then
  out_n=$(cd "$O" && NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" NABU_JIT=0 timeout 120 ./test_run.exe "$D/classes/DeflaterTest.class" DeflaterTest 2>&1 | tr -d '\r')
  out_j=$(cd "$O" && java -cp classes DeflaterTest 2>&1 | tr -d '\r')
  if [ "$out_n" == "$out_j" ]; then echo "PASS DeflaterTest on Windows"; else echo "FAIL DeflaterTest on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
fi
# the JIT (nabu_jit.dll, Cranelift, built with cargo): the same output as java, and the methods really are compiled.
# NABU_WIN_JIT=1 (the CI job) makes a missing cargo an error; without it the tests are skipped.
if command -v cargo >/dev/null 2>&1; then
  (cd "$R/jit" && cargo build --release -q 2>&1 | grep -v "^warning\|^ *|\|^ *-->\|^ *=\|^$\|^[0-9 ]*|" ) 
  JL="$(cygpath -m "$R/jit/target/release/nabu_jit.dll")"
  [ -f "$JL" ] || { echo "FAIL nabu_jit.dll was not built"; exit 1; }
  for t in JitTest JitObjTest JitVirtTest JitNewTest JitTryTest JitLinesTest JitSwitchTest JitStaticsTest JitThreadsTest JitClinitCatchTest JitHiddenStaticTest JitNpeMessageTest; do
    out_j=$(cd "$O" && java -cp classes $t 2>&1 | tr -d '\r')
    out_n=$(cd "$O" && NABU_JIT_LIB="$JL" NABU_JIT_THRESHOLD=5 NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" timeout 120 ./test_run.exe "$D/classes/$t.class" $t 2>&1 | tr -d '\r')
    if [ "$out_n" == "$out_j" ]; then echo "PASS $t with the JIT on Windows"; else echo "FAIL $t with the JIT on Windows"; diff <(echo "$out_j") <(echo "$out_n"); exit 1; fi
  done
  traced=$(cd "$O" && NABU_JIT_LIB="$JL" NABU_JIT_TRACE=1 NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" timeout 120 ./test_run.exe "$D/classes/JitTest.class" JitTest 2>&1 | grep -c "compiled")
  if [ "$traced" -gt 0 ]; then echo "PASS the JIT compiled $traced methods on Windows"; else echo "FAIL the JIT compiled nothing on Windows"; exit 1; fi
elif [ "${NABU_WIN_JIT:-0}" = 1 ]; then echo "FAIL cargo is missing (NABU_WIN_JIT=1)"; exit 1
else echo "SKIP the JIT tests (no cargo)"; fi
# the address of the class of an object decided whether the object looked like an array (about one run in a hundred on Windows, where the
# address space starts at a random place): many short runs, every output must be java's
out_j=$(cd "$O" && java -cp classes ManyThreadsTest 2>&1 | tr -d '\r')
bad=0
for i in $(seq 1 80); do
  out_n=$(cd "$O" && NABU_JIT=0 NABU_DEV_DIR="$D/dev" NABU_CLASSPATH="$D/classes" timeout 120 ./test_run.exe "$D/classes/ManyThreadsTest.class" ManyThreadsTest 2>&1 | tr -d '\r')
  [ "$out_n" == "$out_j" ] || { bad=$((bad + 1)); echo "$out_n" | head -3; }
done
if [ "$bad" = 0 ]; then echo "PASS ManyThreadsTest x80 on Windows"; else echo "FAIL ManyThreadsTest on Windows: $bad of 80 runs differ"; exit 1; fi
