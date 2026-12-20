#!/bin/bash
# Phase 3 of the interpreter: reflection, ServiceLoader, Proxy and ClassLoader through the real JDK classes.
# POSIX only (dlfcn/pthread). Needs a JDK on PATH (javac, jimage). Usage: runtime/run-interp-jdk-tests.sh
# Builds the fixtures the interpreter reads from $NABU_DEV_DIR: jdkclasses/classes (java.base, extracted with
# jimage) and services.txt; the test classes come from runtime/jtest through NABU_CLASSPATH.
set -u
R="$(cd "$(dirname "$0")" && pwd)"
O="${TMPDIR:-/tmp}/nabu-interp-jdk-tests"; rm -rf "$O"; mkdir -p "$O/classes" "$O/dev/jdkclasses"
javac --release 17 -d "$O/classes" "$R"/jtest/*.java || exit 1
javac --release 21 -d "$O/classes" "$R"/jtest21/*.java || exit 1   # pattern switch needs Java 21
jdk_release=$(java -version 2>&1 | sed -n '1s/[^0-9]*\([0-9]*\).*/\1/p')
if [ "${jdk_release:-0}" -ge 25 ]; then javac -nowarn --release 25 -d "$O/classes" "$R"/jtest25/*.java || exit 1; fi   # gatherers, scoped values
# a class with dynamic constants (ldc of a CONSTANT_Dynamic), written with the ClassFile API of JDK 24 or later
jdk_major=$(java -version 2>&1 | sed -n '1s/[^0-9]*\([0-9]*\).*/\1/p')
if [ "${jdk_major:-0}" -ge 24 ]; then java "$R/jtest-gen/GenCondy.java" "$O/classes" || exit 1; fi
java "$R/jtest-gen/GenJsr.java" "$O/classes" || exit 1   # jsr, ret, goto_w by hand (class file version 49)
cp -r "$R"/jtest/springsupport "$O/classes/"   # a resource bundle (SpringSupportTest)
cp -r "$R"/jtest/META-INF "$O/classes/"   # service files, found through NABU_CLASSPATH
# a jar with a class and a service provider that exist nowhere else: read from the zip by the runtime
mkdir -p "$O/jarclasses"
javac --release 17 -cp "$O/classes" -d "$O/jarclasses" "$R"/jtest-jar/*.java || exit 1
cp -r "$R"/jtest-jar/META-INF "$O/jarclasses/"
jar cf "$O/lib.jar" -C "$O/jarclasses" . || exit 1
JH="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
jimage extract --dir "$O/x" --include 'regex:/java.base/.*' "$JH/lib/modules" || exit 1
mkdir -p "$O/dev/jdkclasses/classes"; cp -r "$O"/x/java.base/* "$O/dev/jdkclasses/classes/"
# java.beans (PropertyDescriptor, Introspector: Spring Data reads the properties of an entity through them) is in java.desktop
jimage extract --dir "$O/xd" --include 'regex:/java.desktop/(java/beans|com/sun/beans)/.*' "$JH/lib/modules" && cp -r "$O"/xd/java.desktop/* "$O/dev/jdkclasses/classes/"
# the locale data of other languages than English (LocaleTest)
jimage extract --dir "$O/xl" --include 'regex:/jdk.localedata/sun/.*' "$JH/lib/modules" && cp -r "$O"/xl/jdk.localedata/sun "$O/dev/jdkclasses/classes/"
# the platform MBeans, Preferences (which reads its files as XML) and java.util.logging (ModulePiecesTest)
for m in java.management java.prefs java.xml java.logging; do jimage extract --dir "$O/xm" --include "regex:/$m/.*" "$JH/lib/modules" && cp -r "$O/xm/$m"/* "$O/dev/jdkclasses/classes/"; done
printf 'ServiceTest$Greeter=ServiceTest$En\n' > "$O/dev/services.txt"
export NABU_DEV_DIR="$O/dev" NABU_CLASSPATH="$O/classes:$O/lib.jar"
gcc -w ${NABU_TEST_CFLAGS:--O2 -fno-strict-aliasing} -DNABU_GC_NONE -I"$R" -o "$O/test_run" "$R/test_run.c" "$R"/nabu_runtime.c "$R"/gc_none.c "$R"/nabu_interpreter.c "$R"/nabu_classfile.c "$R"/test_stubs.c -lpthread -ldl -lm || exit 1
gc_flags=$(pkg-config --cflags --libs bdw-gc 2>/dev/null || echo -lgc)
gcc -w -O2 -g -fno-strict-aliasing -DNABU_GC_BOEHM -I"$R" -o "$O/test_run_gc" "$R/test_run.c" "$R"/nabu_runtime.c "$R"/gc_boehm.c "$R"/nabu_interpreter.c "$R"/nabu_classfile.c "$R"/test_stubs.c $gc_flags -lpthread -ldl -lm || exit 1
mkdir -p "$O/one"
cat > "$O/one/VtOne.java" <<'JAVA'
public class VtOne { public static void main(String[] a) throws Exception {
  System.out.println("start");
  Thread t = Thread.ofVirtual().start(() -> System.out.println("in vt"));
  t.join(); System.out.println("joined");
  Thread s = Thread.ofVirtual().start(() -> { try { Thread.sleep(50); } catch (InterruptedException e) {} System.out.println("slept"); });
  s.join(); System.out.println("done"); } }
JAVA
javac --release 21 -d "$O/classes" "$O/one/VtOne.java"
run() { echo "=== $*"; (cd "$O" && env "$@" timeout 120 ./test_run_gc "$O/classes/$T.class" $T 2>&1 | head -30; echo "exit ${PIPESTATUS[0]}"); }
for T in VtOne VirtualThreadsTest; do
  run NABU_CONTINUATIONS=1
  run NABU_CONTINUATIONS=1 NABU_JIT=0
done
T=VtOne
echo "=== lldb"
(cd "$O" && NABU_CONTINUATIONS=1 timeout 200 lldb --batch -o run -o "bt 25" -o "register read" -- ./test_run_gc "$O/classes/VtOne.class" VtOne 2>&1 | tail -60)
T=VirtualThreadsTest
(cd "$O" && NABU_CONTINUATIONS=1 timeout 250 lldb --batch -o run -o "bt 25" -- ./test_run_gc "$O/classes/VirtualThreadsTest.class" VirtualThreadsTest 2>&1 | tail -60)
exit 0
