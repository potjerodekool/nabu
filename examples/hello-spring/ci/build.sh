#!/usr/bin/env bash
# Builds the hello world with nabu-native-image: Spring AOT, Nabu compiles every source, then the native backend.
# Needs: JDK 25 and Maven on the PATH, nabu-maven-plugin 0.1.0-SNAPSHOT in the local repository, the dist of native-image
# (NABU_DIST, default the one of this checkout) and the toolchain of native-image.     output: target/nabu-native/hello
set -euo pipefail
cd "$(dirname "$0")/.."
dist=${NABU_DIST:-$PWD/../../native-image/target/dist}
sep=':'; case "$(uname -s)" in MINGW*|MSYS*) sep=';'; dist=$(cygpath -m "$dist") ;; esac

mvn -B -ntp -q -DskipTests clean compile spring-boot:process-aot
# The CGLIB classes that Spring AOT generated must be in target/classes: Nabu looks for them there.
(cd target/spring-aot/main/classes && find . -name '*SpringCGLIB*' -exec cp --parents {} ../../../classes/ \;)
mvn -B -ntp -q dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=target/cp-runtime.txt
mvn -B -ntp -q -DskipTests -Paot compile

cp="target/classes${sep}target/spring-aot/main/classes${sep}target/spring-aot/main/resources${sep}$(cat target/cp-runtime.txt)"
out=target/nabu-native; mkdir -p "$out"
java -Xmx${NABU_XMX:-10g} -Dnabu.llvm.partitions=2 -Dnabu.inlineInfo=false \
  --enable-native-access=ALL-UNNAMED -cp "$dist/lib/*" io.github.potjerodekool.nabu.nativeimage.NativeImage \
  -cp "$cp" -o hello -d "$out" --gc BOEHM --opt "${NABU_OPT:-DEFAULT}" hello.Main \
  > "$out/build.log" 2> "$out/build.err" || { tail -40 "$out/build.log" "$out/build.err"; exit 1; }
ls -l "$out"/hello*
