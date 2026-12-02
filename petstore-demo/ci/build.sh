#!/usr/bin/env bash
# Builds the petstore with nabu-native-image on Linux: Spring AOT, Nabu compiles every source, then the native backend.
#   ci/build.sh <variant> [extra JVM args of the compiler...]     output: target/nabu-native/<variant>/petstore
#   NABU_PGO=instrument|<file.profdata>  profile-guided build (see below); NABU_PGO_TRAIN=1  the whole cycle in this one build:
#   counters, ci/train.py as the training command, llvm-profdata merge (NABU_LLVM_PROFDATA or the PATH), rebuild.
# Needs: JDK 25 and Maven on the PATH, nabu-maven-plugin 0.1.0-SNAPSHOT in the local repository, the dist of
# native-image (../native-image/target/dist), gcc, libgc-dev, LLVM 22.
set -euo pipefail
cd "$(dirname "$0")/.."
variant=${1:-plain}; shift || true
dist=${NABU_DIST:-$PWD/../native-image/target/dist}

if [ ! -f target/cp-runtime.txt ]; then
  mvn -B -q -DskipTests clean compile spring-boot:process-aot
  # The CGLIB classes that Spring AOT generated must be in target/classes: Nabu looks for them there.
  (cd target/spring-aot/main/classes && find . -name '*SpringCGLIB*' -print0 | xargs -0 -I{} cp --parents {} ../../../classes/)
  mvn -B -q dependency:build-classpath -DincludeScope=runtime -Dmdep.outputFile=target/cp-runtime.txt
  mvn -B -q -DskipTests -Paot compile
fi

cp -r src/main/resources/META-INF target/classes/
# Hibernate 7.4 picks ByteBuddy through ServiceLoader, which cannot define classes in a native image: use a copy without it.
mkdir -p target/native/patched
cp_list=""
IFS=':' read -ra jars < target/cp-runtime.txt || true   # no trailing newline: read returns 1
for j in "${jars[@]}"; do
  case "$j" in
    *hibernate-core-*.jar)
      c=target/native/patched/$(basename "$j"); cp -f "$j" "$c"
      zip -q -d "$c" META-INF/services/org.hibernate.bytecode.spi.BytecodeProvider || true
      j=$PWD/$c ;;
  esac
  cp_list="$cp_list:$j"
done
cp="target/classes:target/spring-aot/main/classes:target/spring-aot/main/resources$cp_list"

out=target/nabu-native/$variant; mkdir -p "$out"
exclude=org.hibernate.dialect.AbstractTransactSQLDialect,org.hibernate.dialect.AzureSQLServerDialect,org.hibernate.dialect.CockroachDialect,org.hibernate.dialect.DB2Dialect,org.hibernate.dialect.DB2iDialect,org.hibernate.dialect.DB2zDialect,org.hibernate.dialect.HANADialect,org.hibernate.dialect.HSQLDialect,org.hibernate.dialect.MariaDBDialect,org.hibernate.dialect.MySQLDialect,org.hibernate.dialect.OracleDialect,org.hibernate.dialect.PostgreSQLDialect,org.hibernate.dialect.PostgresPlusDialect,org.hibernate.dialect.SQLServerDialect,org.hibernate.dialect.SpannerDialect,org.hibernate.dialect.SpannerPostgreSQLDialect,org.hibernate.dialect.SybaseASEDialect,org.hibernate.dialect.SybaseDialect,java.awt.Desktop,java.awt.SystemTray,java.awt.TrayIcon,javax.imageio.
java -Xmx${NABU_XMX:-10g} -Dnabu.llvm.partitions=2 -Dnabu.inlineInfo=false -Dnabu.link.pie=false "$@" \
  --enable-native-access=ALL-UNNAMED -cp "$dist/lib/*" io.github.potjerodekool.nabu.nativeimage.NativeImage \
  -cp "$cp" -o petstore -d "$out" ${NABU_PGO:+--pgo "$NABU_PGO"} ${NABU_PGO_TRAIN:+--pgo-train "python3 $PWD/ci/train.py"} --gc BOEHM --opt "${NABU_OPT:-DEFAULT}" --exclude "$exclude" petstore.Main \
  > "$out/build.log" 2> "$out/build.err" || { tail -40 "$out/build.log" "$out/build.err"; exit 1; }
ls -l "$out/petstore"
