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
# the platform MBeans, Preferences (which reads its files as XML), java.util.logging (ModulePiecesTest) and sun.misc.Unsafe (jdk.unsupported)
for m in java.management java.prefs java.xml java.logging jdk.unsupported; do jimage extract --dir "$O/xm" --include "regex:/$m/.*" "$JH/lib/modules" && cp -r "$O/xm/$m"/* "$O/dev/jdkclasses/classes/"; done
printf 'ServiceTest$Greeter=ServiceTest$En\n' > "$O/dev/services.txt"
export NABU_DEV_DIR="$O/dev" NABU_CLASSPATH="$O/classes:$O/lib.jar"
gcc -w ${NABU_TEST_CFLAGS:--O2 -fno-strict-aliasing} -DNABU_GC_NONE -I"$R" -o "$O/test_run" "$R/test_run.c" "$R"/nabu_runtime.c "$R"/gc_none.c "$R"/nabu_interpreter.c "$R"/nabu_classfile.c "$R"/test_stubs.c -lpthread -ldl -lm || exit 1
# The expected output is English, whatever the language of the machine: for the interpreter and for the java that it is compared
# with. The language of the system itself is checked at the end.
export NABU_SYSPROPS="user.language=en|user.country=US"
java() { command java -Duser.language=en -Duser.country=US "$@"; }
fail=0
# class  expected-output (| separated lines)
check() {
  local out want; out=$(cd "$O" && timeout 60 ./test_run "$O/classes/$1.class" "$1" 2>&1)
  want=$(echo "$2" | tr '|' '\n')
  if [ "$out" == "$want" ]; then echo "PASS $1"; else echo "FAIL $1"; echo "--- got"; echo "$out"; echo "--- want"; echo "$want"; fail=1; fi
}
check ReflectMethodTest '42'
check ReflectTest '42|7|42|count|7|99|x'
check ProxyTest 'hello bob via greet'
check ProxyLambdaTest 'hi bob via greet|true|false'
check LoaderTest 'loader|java.lang.String'
check ServiceTest 'hello|1'
check ServiceMetaTest 'hello meta|1'
check StaticTest 'static-5|6|7|7|int|true'
check BoxTest '6|5|true|true|true|x|8|4|2|flag=false zero=0 c=q s=null b=true'
check ReflectBoxTest 'true|k|3|false|false|5|b|true'
check ReflectInheritTest '8|derived|11|not declared|no such method'
check JarLoadTest '42|from jar'
check VirtualTest '6|27|54|27'
java_out=$(cd "$O" && java -cp classes WideStackTest 2>&1)
wide_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/WideStackTest.class" WideStackTest 2>&1)
if [ "$java_out" == "$wide_out" ]; then echo "PASS WideStackTest"; else echo "FAIL WideStackTest"; diff <(echo "$java_out") <(echo "$wide_out"); fail=1; fi
# the same output as the JVM for the core operations (instanceof, toString in concatenation, doubles, Character, Math, String)
java_out=$(cd "$O" && java -cp classes CoreOpsTest 2>&1)
core_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/CoreOpsTest.class" CoreOpsTest 2>&1)
if [ "$java_out" == "$core_out" ]; then echo "PASS CoreOpsTest"; else echo "FAIL CoreOpsTest"; diff <(echo "$java_out") <(echo "$core_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes BoxedValuesTest 2>&1)
bx_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/BoxedValuesTest.class" BoxedValuesTest 2>&1)
if [ "$java_out" == "$bx_out" ]; then echo "PASS BoxedValuesTest"; else echo "FAIL BoxedValuesTest"; diff <(echo "$java_out") <(echo "$bx_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes SpringSupportTest 2>&1)
sp_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 60 ./test_run "$O/classes/SpringSupportTest.class" SpringSupportTest 2>&1)
if [ "$java_out" == "$sp_out" ]; then echo "PASS SpringSupportTest"; else echo "FAIL SpringSupportTest"; diff <(echo "$java_out") <(echo "$sp_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes MissingPiecesTest 2>/dev/null)
mp_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/MissingPiecesTest.class" MissingPiecesTest 2>/dev/null)
if [ "$java_out" == "$mp_out" ]; then echo "PASS MissingPiecesTest"; else echo "FAIL MissingPiecesTest"; diff <(echo "$java_out") <(echo "$mp_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes ModulePiecesTest 2>/dev/null)
md_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/ModulePiecesTest.class" ModulePiecesTest 2>/dev/null)
if [ "$java_out" == "$md_out" ]; then echo "PASS ModulePiecesTest"; else echo "FAIL ModulePiecesTest"; diff <(echo "$java_out") <(echo "$md_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes StreamsTest 2>&1)
st_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/StreamsTest.class" StreamsTest 2>&1)
if [ "$java_out" == "$st_out" ]; then echo "PASS StreamsTest"; else echo "FAIL StreamsTest"; diff <(echo "$java_out") <(echo "$st_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes JdkCollectionsTest 2>&1)
coll_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/JdkCollectionsTest.class" JdkCollectionsTest 2>&1)
if [ "$java_out" == "$coll_out" ]; then echo "PASS JdkCollectionsTest"; else echo "FAIL JdkCollectionsTest"; diff <(echo "$java_out") <(echo "$coll_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes RegexTest 2>&1)
re_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/RegexTest.class" RegexTest 2>&1)
if [ "$java_out" == "$re_out" ]; then echo "PASS RegexTest"; else echo "FAIL RegexTest"; diff <(echo "$java_out") <(echo "$re_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes RecordTest 2>&1)
rc_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/RecordTest.class" RecordTest 2>&1)
if [ "$java_out" == "$rc_out" ]; then echo "PASS RecordTest"; else echo "FAIL RecordTest"; diff <(echo "$java_out") <(echo "$rc_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes PatternSwitchTest 2>&1)
ps_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/PatternSwitchTest.class" PatternSwitchTest 2>&1)
if [ "$java_out" == "$ps_out" ]; then echo "PASS PatternSwitchTest"; else echo "FAIL PatternSwitchTest"; diff <(echo "$java_out") <(echo "$ps_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes NetSelectorTest 2>&1)
ns_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/NetSelectorTest.class" NetSelectorTest 2>&1)
if [ "$java_out" == "$ns_out" ]; then echo "PASS NetSelectorTest"; else echo "FAIL NetSelectorTest"; diff <(echo "$java_out") <(echo "$ns_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes ThreadTraceTest 2>&1)
tt_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/ThreadTraceTest.class" ThreadTraceTest 2>&1)
if [ "$java_out" == "$tt_out" ]; then echo "PASS ThreadTraceTest"; else echo "FAIL ThreadTraceTest"; diff <(echo "$java_out") <(echo "$tt_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes EnumSwitchTest 2>&1)
es_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/EnumSwitchTest.class" EnumSwitchTest 2>&1)
if [ "$java_out" == "$es_out" ]; then echo "PASS EnumSwitchTest"; else echo "FAIL EnumSwitchTest"; diff <(echo "$java_out") <(echo "$es_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes ThreadsTest 2>&1)
th_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/ThreadsTest.class" ThreadsTest 2>&1)
if [ "$java_out" == "$th_out" ]; then echo "PASS ThreadsTest"; else echo "FAIL ThreadsTest"; diff <(echo "$java_out") <(echo "$th_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes Threads2Test 2>&1)
th2_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/Threads2Test.class" Threads2Test 2>&1)
if [ "$java_out" == "$th2_out" ]; then echo "PASS Threads2Test"; else echo "FAIL Threads2Test"; diff <(echo "$java_out") <(echo "$th2_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes ForkJoinTest 2>&1)
fj_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/ForkJoinTest.class" ForkJoinTest 2>&1)
if [ "$java_out" == "$fj_out" ]; then echo "PASS ForkJoinTest"; else echo "FAIL ForkJoinTest"; diff <(echo "$java_out") <(echo "$fj_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes MonitorsTest 2>&1)
mo_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/MonitorsTest.class" MonitorsTest 2>&1)
if [ "$java_out" == "$mo_out" ]; then echo "PASS MonitorsTest"; else echo "FAIL MonitorsTest"; diff <(echo "$java_out") <(echo "$mo_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes MethodHandlesTest 2>&1)
mh_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/MethodHandlesTest.class" MethodHandlesTest 2>&1)
if [ "$java_out" == "$mh_out" ]; then echo "PASS MethodHandlesTest"; else echo "FAIL MethodHandlesTest"; diff <(echo "$java_out") <(echo "$mh_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes MethodHandles2Test 2>&1)
m2_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/MethodHandles2Test.class" MethodHandles2Test 2>&1)
if [ "$java_out" == "$m2_out" ]; then echo "PASS MethodHandles2Test"; else echo "FAIL MethodHandles2Test"; diff <(echo "$java_out") <(echo "$m2_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes ReferencesTest 2>&1)
rf_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/ReferencesTest.class" ReferencesTest 2>&1)
if [ "$java_out" == "$rf_out" ]; then echo "PASS ReferencesTest"; else echo "FAIL ReferencesTest"; diff <(echo "$java_out") <(echo "$rf_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes RevealDirectTest 2>&1)
rd_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/RevealDirectTest.class" RevealDirectTest 2>&1)
if [ "$java_out" == "$rd_out" ]; then echo "PASS RevealDirectTest"; else echo "FAIL RevealDirectTest"; diff <(echo "$java_out") <(echo "$rd_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes SbCapacityTest 2>&1)
sc_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/SbCapacityTest.class" SbCapacityTest 2>&1)
if [ "$java_out" == "$sc_out" ]; then echo "PASS SbCapacityTest"; else echo "FAIL SbCapacityTest"; diff <(echo "$java_out") <(echo "$sc_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes NativeSortTest 2>&1)
ns_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/NativeSortTest.class" NativeSortTest 2>&1)
if [ "$java_out" == "$ns_out" ]; then echo "PASS NativeSortTest"; else echo "FAIL NativeSortTest"; diff <(echo "$java_out") <(echo "$ns_out"); fail=1; fi
ns_out=$(cd "$O" && NABU_GIL=1 timeout 120 ./test_run "$O/classes/NativeSortTest.class" NativeSortTest 2>&1)
if [ "$java_out" == "$ns_out" ]; then echo "PASS NativeSortTest (NABU_GIL=1)"; else echo "FAIL NativeSortTest (NABU_GIL=1)"; diff <(echo "$java_out") <(echo "$ns_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes LoopChecksTest 2>&1)
lc_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/LoopChecksTest.class" LoopChecksTest 2>&1)
if [ "$java_out" == "$lc_out" ]; then echo "PASS LoopChecksTest"; else echo "FAIL LoopChecksTest"; diff <(echo "$java_out") <(echo "$lc_out"); fail=1; fi
java_out=$(cd "$O" && java -Duser.language=en -cp classes StringApiTest 2>&1)
sa_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/StringApiTest.class" StringApiTest 2>&1)
if [ "$java_out" == "$sa_out" ]; then echo "PASS StringApiTest"; else echo "FAIL StringApiTest"; diff <(echo "$java_out") <(echo "$sa_out"); fail=1; fi
java_out=$(cd "$O" && java -Duser.language=en -cp classes StringBytesTest 2>&1)
sa_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/StringBytesTest.class" StringBytesTest 2>&1)
if [ "$java_out" == "$sa_out" ]; then echo "PASS StringBytesTest"; else echo "FAIL StringBytesTest"; diff <(echo "$java_out") <(echo "$sa_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes SunMiscUnsafeTest 2>&1 | grep -v "warning\|WARNING")
su_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/SunMiscUnsafeTest.class" SunMiscUnsafeTest 2>&1 | grep -v "warning\|WARNING")
if [ "$java_out" == "$su_out" ]; then echo "PASS SunMiscUnsafeTest"; else echo "FAIL SunMiscUnsafeTest"; diff <(echo "$java_out") <(echo "$su_out"); fail=1; fi
# System.in: the three lines are piped in
java_out=$(cd "$O" && printf 'first line\n42 tail\n' | java -cp classes SystemInTest 2>&1)
si_out=$(cd "$O" && printf 'first line\n42 tail\n' | timeout 60 ./test_run "$O/classes/SystemInTest.class" SystemInTest 2>&1)
if [ "$java_out" == "$si_out" ]; then echo "PASS SystemInTest"; else echo "FAIL SystemInTest"; diff <(echo "$java_out") <(echo "$si_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes SystemPropertiesTest 2>&1)
sp_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/SystemPropertiesTest.class" SystemPropertiesTest 2>&1)
if [ "$java_out" == "$sp_out" ]; then echo "PASS SystemPropertiesTest"; else echo "FAIL SystemPropertiesTest"; diff <(echo "$java_out") <(echo "$sp_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes FieldsTest 2>&1)
fl_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/FieldsTest.class" FieldsTest 2>&1)
if [ "$java_out" == "$fl_out" ]; then echo "PASS FieldsTest"; else echo "FAIL FieldsTest"; diff <(echo "$java_out") <(echo "$fl_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes StringBuildersTest 2>&1)
sb_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/StringBuildersTest.class" StringBuildersTest 2>&1)
if [ "$java_out" == "$sb_out" ]; then echo "PASS StringBuildersTest"; else echo "FAIL StringBuildersTest"; diff <(echo "$java_out") <(echo "$sb_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes PrintFormatTest 2>&1)
pf_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/PrintFormatTest.class" PrintFormatTest 2>&1)
if [ "$java_out" == "$pf_out" ]; then echo "PASS PrintFormatTest"; else echo "FAIL PrintFormatTest"; diff <(echo "$java_out") <(echo "$pf_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes DigestTest 2>&1)
dg_out=$(cd "$O" && NABU_DEV_DIR="$O/dev" NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/DigestTest.class" DigestTest 2>&1)
if [ "$java_out" == "$dg_out" ]; then echo "PASS DigestTest"; else echo "FAIL DigestTest"; diff <(echo "$java_out") <(echo "$dg_out"); fail=1; fi
# DecimalFormat / NumberFormat run as bytecode (StringBuilder.repeat, Double.doubleToRawLongBits as natives), with the wide <clinit> list
java_out=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes DecimalFormatTest 2>&1)
df_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/DecimalFormatTest.class" DecimalFormatTest 2>&1)
if [ "$java_out" == "$df_out" ]; then echo "PASS DecimalFormatTest"; else echo "FAIL DecimalFormatTest"; diff <(echo "$java_out") <(echo "$df_out"); fail=1; fi
# Class.getResourceAsStream (currency.data from the JDK classes), DataInputStream.readUTF, Currency
java_out=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes CurrencyTest 2>&1)
cu_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/CurrencyTest.class" CurrencyTest 2>&1)
if [ "$java_out" == "$cu_out" ]; then echo "PASS CurrencyTest"; else echo "FAIL CurrencyTest"; diff <(echo "$java_out") <(echo "$cu_out"); fail=1; fi
# a boxed Byte or Short is a tagged value: %02x of a negative byte, getClass, instanceof, compareTo, Number.xxxValue
java_out=$(cd "$O" && java -cp classes ByteShortBoxTest 2>&1)
bs_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/ByteShortBoxTest.class" ByteShortBoxTest 2>&1)
if [ "$java_out" == "$bs_out" ]; then echo "PASS ByteShortBoxTest"; else echo "FAIL ByteShortBoxTest"; diff <(echo "$java_out") <(echo "$bs_out"); fail=1; fi
# the locale data of java.base (CLDR bundles): needs literals and intern() to be one object (Control.toBundleName compares with "")
java_out=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes LocaleDataTest 2>&1)
ld_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/LocaleDataTest.class" LocaleDataTest 2>&1)
if [ "$java_out" == "$ld_out" ]; then echo "PASS LocaleDataTest"; else echo "FAIL LocaleDataTest"; diff <(echo "$java_out") <(echo "$ld_out"); fail=1; fi
# a mix of the JDK API (streams, records, time, regex, BigDecimal, collections, formats, exception messages) against java
java_out=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes JdkApiTest 2>&1)
ja_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/JdkApiTest.class" JdkApiTest 2>&1)
if [ "$java_out" == "$ja_out" ]; then echo "PASS JdkApiTest"; else echo "FAIL JdkApiTest"; diff <(echo "$java_out") <(echo "$ja_out"); fail=1; fi
# the same for I/O, concurrency, charsets, numbers and arrays (Files is not in it: sun.nio.fs is not served yet)
java_out=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes JdkApi2Test 2>&1)
ja2_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/JdkApi2Test.class" JdkApi2Test 2>&1)
if [ "$java_out" == "$ja2_out" ]; then echo "PASS JdkApi2Test"; else echo "FAIL JdkApi2Test"; diff <(echo "$java_out") <(echo "$ja2_out"); fail=1; fi
# java.io files: File, FileReader/Writer, FileInput/OutputStream, Scanner(File), PrintWriter(File), RandomAccessFile (natives of nabu_fileio.h)
java_out=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes FileIoTest 2>&1)
fi_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/FileIoTest.class" FileIoTest 2>&1)
if [ "$java_out" == "$fi_out" ]; then echo "PASS FileIoTest"; else echo "FAIL FileIoTest"; diff <(echo "$java_out") <(echo "$fi_out"); fail=1; fi
# java.nio.file: a Path is a String, Files are natives (nabu_nio.h)
java_out=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes NioFilesTest 2>&1)
nio_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/NioFilesTest.class" NioFilesTest 2>&1)
if [ "$java_out" == "$nio_out" ]; then echo "PASS NioFilesTest"; else echo "FAIL NioFilesTest"; diff <(echo "$java_out") <(echo "$nio_out"); fail=1; fi
# a spinning thread gives the others their turn, also inside reflection, an executor and a parallel stream
java_out=$(cd "$O" && java -cp classes PreemptTest 2>&1 | grep -v warning)
pre_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/PreemptTest.class" PreemptTest 2>&1)
if [ "$java_out" == "$pre_out" ]; then echo "PASS PreemptTest"; else echo "FAIL PreemptTest"; diff <(echo "$java_out") <(echo "$pre_out"); fail=1; fi
# System.exit: output, shutdown hook and exit code
java_out=$(cd "$O" && java -cp classes ExitTest 2>&1; echo "rc=$?")
ex_out=$(cd "$O" && NABU_JDK_CLINIT='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/' timeout 120 ./test_run "$O/classes/ExitTest.class" ExitTest 2>&1; echo "rc=$?")
if [ "$java_out" == "$ex_out" ]; then echo "PASS ExitTest"; else echo "FAIL ExitTest"; diff <(echo "$java_out") <(echo "$ex_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes WrappersTest 2>&1)
wr_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/WrappersTest.class" WrappersTest 2>&1)
if [ "$java_out" == "$wr_out" ]; then echo "PASS WrappersTest"; else echo "FAIL WrappersTest"; diff <(echo "$java_out") <(echo "$wr_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes PreemptionTest 2>&1)
pr_out=$(cd "$O" && timeout 120 ./test_run "$O/classes/PreemptionTest.class" PreemptionTest 2>&1)
if [ "$java_out" == "$pr_out" ]; then echo "PASS PreemptionTest"; else echo "FAIL PreemptionTest"; diff <(echo "$java_out") <(echo "$pr_out"); fail=1; fi
java_out=$(cd "$O" && java -cp classes StringsTest 2>&1)
sg_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/StringsTest.class" StringsTest 2>&1)
if [ "$java_out" == "$sg_out" ]; then echo "PASS StringsTest"; else echo "FAIL StringsTest"; diff <(echo "$java_out") <(echo "$sg_out"); fail=1; fi
if [ -f "$O/classes/CondyTest.class" ]; then
java_out=$(cd "$O" && java -cp classes CondyTest 2>&1)
cd_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/CondyTest.class" CondyTest 2>&1)
if [ "$java_out" == "$cd_out" ]; then echo "PASS CondyTest"; else echo "FAIL CondyTest"; diff <(echo "$java_out") <(echo "$cd_out"); fail=1; fi
fi
java_out=$(cd "$O" && java -cp classes ReflectByNameTest 2>&1)
rn_out=$(cd "$O" && timeout 60 ./test_run "$O/classes/ReflectByNameTest.class" ReflectByNameTest 2>&1)
if [ "$java_out" == "$rn_out" ]; then echo "PASS ReflectByNameTest"; else echo "FAIL ReflectByNameTest"; diff <(echo "$java_out") <(echo "$rn_out"); fail=1; fi
# jsr, jsr_w, ret, wide ret and goto_w: interpreted, and (the JIT does not compile jsr; goto_w is a goto) with the JIT
java_out=$(cd "$O" && java -cp classes JsrTest 2>&1)
js_out=$(cd "$O" && NABU_JIT=0 timeout 60 ./test_run "$O/classes/JsrTest.class" JsrTest 2>&1)
if [ "$java_out" == "$js_out" ]; then echo "PASS JsrTest"; else echo "FAIL JsrTest"; diff <(echo "$java_out") <(echo "$js_out"); fail=1; fi
# the method JIT (runtime/jit, needs cargo): the same output with and without it, and with it for the compiled calls
if command -v cargo >/dev/null 2>&1; then
  (cd "$R/jit" && cargo build --release -q) || exit 1
  JITLIB="$R/jit/target/release/libnabu_jit.so"
  [ "$(uname)" == Darwin ] && JITLIB="$R/jit/target/release/libnabu_jit.dylib"
  # without the library the interpreter just goes on without the JIT, and the tests "with the JIT" would say nothing
  [ -f "$JITLIB" ] || { echo "FAIL no JIT library $JITLIB"; exit 1; }
  export NABU_JIT_LIB="$JITLIB" NABU_JIT_THRESHOLD=5
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitTest.class" JitTest 2>&1)
  out_int=$(cd "$O" && NABU_JIT=0 timeout 60 ./test_run "$O/classes/JitTest.class" JitTest 2>&1)
  if [ "$out_jit" == "$out_int" ] && echo "$out_jit" | grep -q 'div0'; then echo "PASS JitTest"; else echo "FAIL JitTest"; echo "--- jit"; echo "$out_jit"; echo "--- interpreted"; echo "$out_int"; fail=1; fi
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitObjTest.class" JitObjTest 2>&1)
  out_int=$(cd "$O" && NABU_JIT=0 timeout 60 ./test_run "$O/classes/JitObjTest.class" JitObjTest 2>&1)
  if [ "$out_jit" == "$out_int" ] && echo "$out_jit" | grep -q 'npe2'; then echo "PASS JitObjTest"; else echo "FAIL JitObjTest"; echo "--- jit"; echo "$out_jit"; echo "--- interpreted"; echo "$out_int"; fail=1; fi
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitVirtTest.class" JitVirtTest 2>&1)
  out_int=$(cd "$O" && NABU_JIT=0 timeout 60 ./test_run "$O/classes/JitVirtTest.class" JitVirtTest 2>&1)
  if [ "$out_jit" == "$out_int" ] && [ -n "$out_jit" ]; then echo "PASS JitVirtTest"; else echo "FAIL JitVirtTest"; echo "--- jit"; echo "$out_jit"; echo "--- interpreted"; echo "$out_int"; fail=1; fi
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitNewTest.class" JitNewTest 2>&1)
  out_int=$(cd "$O" && NABU_JIT=0 timeout 60 ./test_run "$O/classes/JitNewTest.class" JitNewTest 2>&1)
  if [ "$out_jit" == "$out_int" ] && echo "$out_jit" | grep -q 'ise'; then echo "PASS JitNewTest"; else echo "FAIL JitNewTest"; echo "--- jit"; echo "$out_jit"; echo "--- interpreted"; echo "$out_int"; fail=1; fi
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitTryTest.class" JitTryTest 2>&1)
  out_int=$(cd "$O" && NABU_JIT=0 timeout 60 ./test_run "$O/classes/JitTryTest.class" JitTryTest 2>&1)
  out_java=$(cd "$O" && java -cp classes JitTryTest 2>&1)
  if [ "$out_jit" == "$out_int" ] && [ "$out_jit" == "$out_java" ]; then echo "PASS JitTryTest"; else echo "FAIL JitTryTest"; echo "--- jit"; echo "$out_jit"; echo "--- interpreted"; echo "$out_int"; echo "--- java"; echo "$out_java"; fail=1; fi
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitLinesTest.class" JitLinesTest 2>&1)
  out_int=$(cd "$O" && NABU_JIT=0 timeout 60 ./test_run "$O/classes/JitLinesTest.class" JitLinesTest 2>&1)
  out_java=$(cd "$O" && java -cp classes JitLinesTest 2>&1)
  if [ "$out_jit" == "$out_int" ] && [ "$out_jit" == "$out_java" ]; then echo "PASS JitLinesTest"; else echo "FAIL JitLinesTest"; echo "--- jit"; echo "$out_jit"; echo "--- interpreted"; echo "$out_int"; echo "--- java"; echo "$out_java"; fail=1; fi
  out_jit=$(cd "$O" && timeout 120 ./test_run "$O/classes/DeepTraceTest.class" DeepTraceTest 2>&1)
  out_int=$(cd "$O" && NABU_JIT=0 timeout 120 ./test_run "$O/classes/DeepTraceTest.class" DeepTraceTest 2>&1)
  out_java=$(cd "$O" && java -cp classes DeepTraceTest 2>&1)
  if [ "$out_jit" == "$out_int" ] && [ "$out_jit" == "$out_java" ]; then echo "PASS DeepTraceTest"; else echo "FAIL DeepTraceTest"; echo "--- jit"; echo "$out_jit"; echo "--- interpreted"; echo "$out_int"; echo "--- java"; echo "$out_java"; fail=1; fi
  out_jit=$(cd "$O" && NABU_JIT_THRESHOLD=1 timeout 60 ./test_run "$O/classes/JsrTest.class" JsrTest 2>&1)
  if [ "$out_jit" == "$java_out" ]; then echo "PASS JsrTest (jit)"; else echo "FAIL JsrTest (jit)"; diff <(echo "$java_out") <(echo "$out_jit"); fail=1; fi
  out_jit=$(cd "$O" && timeout 120 ./test_run "$O/classes/JitThreadsTest.class" JitThreadsTest 2>&1)
  out_java=$(cd "$O" && java -cp classes JitThreadsTest 2>&1)
  if [ "$out_jit" == "$out_java" ]; then echo "PASS JitThreadsTest"; else echo "FAIL JitThreadsTest"; diff <(echo "$out_java") <(echo "$out_jit"); fail=1; fi
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitSwitchTest.class" JitSwitchTest 2>&1)
  out_java=$(cd "$O" && java -cp classes JitSwitchTest 2>&1)
  if [ "$out_jit" == "$out_java" ]; then echo "PASS JitSwitchTest"; else echo "FAIL JitSwitchTest"; echo "--- jit"; echo "$out_jit"; echo "--- java"; echo "$out_java"; fail=1; fi
  out_jit=$(cd "$O" && timeout 60 ./test_run "$O/classes/JitStaticsTest.class" JitStaticsTest 2>&1)
  out_java=$(cd "$O" && java -cp classes JitStaticsTest 2>&1)
  if [ "$out_jit" == "$out_java" ]; then echo "PASS JitStaticsTest"; else echo "FAIL JitStaticsTest"; diff <(echo "$out_java") <(echo "$out_jit"); fail=1; fi
  # a method with new String(...) is not compiled (the interpreter swaps the placeholder object on its stack): the strings come out right
  out_jit=$(cd "$O" && NABU_JIT_THRESHOLD=2 timeout 60 ./test_run "$O/classes/StringsTest.class" StringsTest 2>&1)
  out_java=$(cd "$O" && java -cp classes StringsTest 2>&1)
  if [ "$out_jit" == "$out_java" ]; then echo "PASS StringsTest with the JIT"; else echo "FAIL StringsTest with the JIT"; diff <(echo "$out_java") <(echo "$out_jit"); fail=1; fi
  # almost everything compiled (threshold 2): a <clinit> that runs while the compiler works must not wait for the compiler's lock, and a
  # compiled call of a record's toString names the record
  # (JitClinitCatchTest: compiling a <clinit> must not initialize the classes its code only names, GenericsReflectTest: generic signatures)
  for t in EnumSwitchTest PatternSwitchTest StreamsTest RecordTest JitClinitCatchTest GenericsReflectTest JitNpeMessageTest JitHiddenStaticTest StackOverflowTest InheritedStaticTest ArithmeticTest BoxIdentityTest; do
    out_jit=$(cd "$O" && NABU_JIT_THRESHOLD=2 timeout 60 ./test_run "$O/classes/$t.class" $t 2>&1)
    out_java=$(cd "$O" && java -cp classes $t 2>&1)
    if [ "$out_jit" == "$out_java" ]; then echo "PASS $t with the JIT"; else echo "FAIL $t with the JIT"; diff <(echo "$out_java") <(echo "$out_jit"); fail=1; fi
  done
  # the JDK's own methods compile too (lenient about nulls, like the interpreter): with the threshold at 2 the output is that of the
  # JDK classes interpreted (NABU_JIT_JDK=0)
  for t in SpringSupportTest JdkCollectionsTest MethodHandlesTest ForkJoinTest OracleMixTest StreamsTest RegexTest DecimalFormatTest; do
    jc=""; if [ $t == DecimalFormatTest ]; then jc='java/io/:java/nio/:java/text/:java/net/:java/security/:jdk/:sun/:java/util/:java/math/:java/time/:java/lang/:-java/lang/reflect/:-java/lang/invoke/'; fi   # (it needs the JDK's <clinit>s)
    out_jit=$(cd "$O" && NABU_JDK_CLINIT="$jc" NABU_JIT_THRESHOLD=2 timeout 120 ./test_run "$O/classes/$t.class" $t 2>&1)
    out_int=$(cd "$O" && NABU_JDK_CLINIT="$jc" NABU_JIT_JDK=0 timeout 120 ./test_run "$O/classes/$t.class" $t 2>&1)
    if [ "$out_jit" == "$out_int" ]; then echo "PASS $t with the JIT on the JDK"; else echo "FAIL $t with the JIT on the JDK"; diff <(echo "$out_int") <(echo "$out_jit") | head -20; fail=1; fi
  done
  unset NABU_JIT_LIB NABU_JIT_THRESHOLD
fi
# casts and array stores of values that are no object of the interpreter, against java
out_j=$(cd "$O" && java -cp classes CastStoreTest 2>&1)
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/CastStoreTest.class" CastStoreTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS CastStoreTest against java"; else echo "FAIL CastStoreTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# boxed Integers, Shorts and Characters inside and outside the cache, against java
out_j=$(cd "$O" && java -cp classes BoxIdentityTest 2>&1)
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/BoxIdentityTest.class" BoxIdentityTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS BoxIdentityTest against java"; else echo "FAIL BoxIdentityTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# division by zero and the texts of numbers, against java
out_j=$(cd "$O" && java -cp classes ArithmeticTest 2>&1)
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/ArithmeticTest.class" ArithmeticTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS ArithmeticTest against java"; else echo "FAIL ArithmeticTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# which classes an inherited static member initializes, against java
out_j=$(cd "$O" && java -cp classes InheritedStaticTest 2>&1)
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/InheritedStaticTest.class" InheritedStaticTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS InheritedStaticTest against java"; else echo "FAIL InheritedStaticTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
check WideParamsTest '3.75|115|1.5'
# the JVM as the oracle: a broad mix of JDK APIs (collections, streams, text, BigDecimal, java.time, records, pattern switch)
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/OracleMixTest.class" OracleMixTest 2>&1)
out_j=$(cd "$O" && java -cp classes OracleMixTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS OracleMixTest against java"; else echo "FAIL OracleMixTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# nulls in code of the program (NullPointerException), casts of a String, equals of arrays, upper case that grows, UTF-32, "... n more",
# MethodHandleProxies, against java, interpreted and compiled
out_j=$(cd "$O" && java -Duser.language=en -cp classes OpenPointsTest 2>&1)
for jt in "" 2; do
  out_n=$(cd "$O" && NABU_JIT_THRESHOLD="$jt" timeout 120 ./test_run "$O/classes/OpenPointsTest.class" OpenPointsTest 2>&1)
  if [ "$out_n" == "$out_j" ]; then echo "PASS OpenPointsTest against java $jt"; else echo "FAIL OpenPointsTest against java $jt"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
done
# class names and reflection, records, sealed types, virtual thread executors, Timer, formatting, against java
out_j=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes JvmCompareTest 2>&1)
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/JvmCompareTest.class" JvmCompareTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS JvmCompareTest against java"; else echo "FAIL JvmCompareTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# compression (the zlib of the system) and reading it back, against java; a zip entry needs the time zones of the JDK, found through the java on the PATH
out_j=$(cd "$O" && java -cp classes DeflaterTest 2>&1)
out_n=$(cd "$O" && JAVA_HOME= timeout 120 ./test_run "$O/classes/DeflaterTest.class" DeflaterTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS DeflaterTest against java"; else echo "FAIL DeflaterTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# serialization round trips (boxes, all field kinds, readResolve, readObject, collections, records), against java
out_j=$(cd "$O" && java -Duser.language=en -cp classes SerializationTest 2>&1)
out_n=$(cd "$O" && timeout 300 ./test_run "$O/classes/SerializationTest.class" SerializationTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS SerializationTest against java"; else echo "FAIL SerializationTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# time zones and the formats of other locales (jdk.localedata), against java
out_j=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes LocaleTest 2>&1)
out_n=$(cd "$O" && timeout 300 ./test_run "$O/classes/LocaleTest.class" LocaleTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS LocaleTest against java"; else echo "FAIL LocaleTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# MethodHandles.loop, Normalizer and view buffers, null texts, against java
out_j=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes LeftoversTest 2>&1)
out_n=$(cd "$O" && timeout 300 ./test_run "$O/classes/LeftoversTest.class" LeftoversTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS LeftoversTest against java"; else echo "FAIL LeftoversTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# the class of an array (getClass, instanceof, Arrays.deepToString, copyOf, Array.newInstance, ArrayStoreException), against java
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/ArrayClassTest.class" ArrayClassTest 2>&1)
out_j=$(cd "$O" && java -Duser.language=en -cp classes ArrayClassTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS ArrayClassTest against java"; else echo "FAIL ArrayClassTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# non-ASCII text (UTF-8 inside, UTF-16 for Java), against java
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/Utf8Test.class" Utf8Test 2>&1)
out_j=$(cd "$O" && java -Duser.language=en -cp classes Utf8Test 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS Utf8Test against java"; else echo "FAIL Utf8Test against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# the encodings, the hash and the builders that the JDK does over the byte array of a String, against java
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/StringBytesTest.class" StringBytesTest 2>&1)
out_j=$(cd "$O" && java -Duser.language=en -cp classes StringBytesTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS StringBytesTest against java"; else echo "FAIL StringBytesTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/MethodHandleLoopChecksTest.class" MethodHandleLoopChecksTest 2>&1)
out_j=$(cd "$O" && java -cp classes MethodHandleLoopChecksTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS MethodHandleLoopChecksTest against java"; else echo "FAIL MethodHandleLoopChecksTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/TurkishCaseTest.class" TurkishCaseTest 2>&1)
out_j=$(cd "$O" && java -cp classes TurkishCaseTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS TurkishCaseTest against java"; else echo "FAIL TurkishCaseTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/StringBuilderUnitsTest.class" StringBuilderUnitsTest 2>&1)
out_j=$(cd "$O" && java -cp classes StringBuilderUnitsTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS StringBuilderUnitsTest against java"; else echo "FAIL StringBuilderUnitsTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# Unicode tables (case, letters, digits, whitespace), regionMatches/startsWith offsets, UTF-16, against java
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/UnicodeGapsTest.class" UnicodeGapsTest 2>&1)
out_j=$(cd "$O" && java -Duser.language=en -cp classes UnicodeGapsTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS UnicodeGapsTest against java"; else echo "FAIL UnicodeGapsTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# String.format / printf (Formatter rules: flags, indexes, %g %e %h, BigInteger/BigDecimal, the format exceptions), against java
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/FormatTest.class" FormatTest 2>&1)
out_j=$(cd "$O" && java -Duser.language=en -cp classes FormatTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS FormatTest against java"; else echo "FAIL FormatTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# reflection: Field.getX/setX widen and refuse to narrow, against java
out_n=$(cd "$O" && timeout 120 ./test_run "$O/classes/FieldWidenTest.class" FieldWidenTest 2>&1)
out_j=$(cd "$O" && java -Duser.language=en -cp classes FieldWidenTest 2>&1)
if [ "$out_n" == "$out_j" ]; then echo "PASS FieldWidenTest against java"; else echo "FAIL FieldWidenTest against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
# more of the JDK API (collections, streams, text, numbers, java.time, the language and reflection, concurrency, I/O), against java
for t in ApiCollectionsTest ApiTextTest ApiLanguageTest ApiConcurrencyTest ApiGapsTest StackWalkerTest ProcessTest ClassLoaderTest VirtualThreadsTest; do
  [ -f "$O/classes/$t.class" ] || continue
  out_j=$(cd "$O" && java -Duser.language=en -Duser.country=US -cp classes $t 2>&1 | sed 's/@[0-9a-f]*/@/g')
  out_n=$(cd "$O" && timeout 300 ./test_run "$O/classes/$t.class" $t 2>&1 | sed 's/@[0-9a-f]*/@/g')
  if [ "$out_n" == "$out_j" ]; then echo "PASS $t against java"; else echo "FAIL $t against java"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
done
# the runtime with the collector (libgc), as a native executable has it: objects are collected and references follow
gc_flags=$(pkg-config --cflags --libs bdw-gc 2>/dev/null || echo -lgc)
if printf '#include <gc.h>\nint main(void) { GC_init(); return 0; }\n' | gcc -x c - -o "$O/has_gc" $gc_flags 2>/dev/null; then
  gcc -w ${NABU_TEST_CFLAGS:--O2 -fno-strict-aliasing} -DNABU_GC_BOEHM -I"$R" -o "$O/test_run_gc" "$R/test_run.c" "$R"/nabu_runtime.c "$R"/gc_boehm.c "$R"/nabu_interpreter.c "$R"/nabu_classfile.c "$R"/test_stubs.c $gc_flags -lpthread -ldl -lm || exit 1
  for t in CollectorTest ThreadsTest StreamsTest JdkCollectionsTest VirtualThreadsTest; do
    out_j=$(cd "$O" && java -cp classes $t 2>&1 | sed 's/@[0-9a-f]*/@/g')
    out_n=$(cd "$O" && timeout 300 ./test_run_gc "$O/classes/$t.class" $t 2>&1 | sed 's/@[0-9a-f]*/@/g')
    if [ "$out_n" == "$out_j" ]; then echo "PASS $t with the collector"; else echo "FAIL $t with the collector"; diff <(echo "$out_j") <(echo "$out_n"); fail=1; fi
  done
else
  echo "SKIP the tests with the collector: libgc is not installed"
fi
# the language of the system (above it is set to English)
lang_out=$(cd "$O" && env -u NABU_SYSPROPS LC_ALL=nl_NL.UTF-8 timeout 60 ./test_run "$O/classes/SystemLanguageTest.class" SystemLanguageTest 2>&1)
if [ "$lang_out" == $'nl NL\n1.234.567,50' ]; then echo "PASS SystemLanguageTest"; else echo "FAIL SystemLanguageTest"; echo "$lang_out"; fail=1; fi
exit $fail
