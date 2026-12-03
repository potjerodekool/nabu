#!/bin/sh
# Tries an installation of Nabu with the native backend: the commands, and a native build of a small program.
#   usage: smoke-test.sh <nabu home>
# Used by the release workflow after install.sh or install.ps1 has installed a release made by that workflow.
set -eu

home="${1:?usage: smoke-test.sh <nabu home>}"
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) nabu="$home/bin/nabu.cmd"; exe=hello.exe ;;
    *) nabu="$home/bin/nabu"; exe=hello ;;
esac

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

echo "== nabu version"
"$nabu" version
echo "== nabu doctor"
"$nabu" doctor

echo "== a project built without Maven or Gradle"
mkdir -p "$work/ws/hello/src/main/java/demo"
cat > "$work/ws/project.toml" <<'EOF'
[workspace]
members = ["hello"]

[java]
min = 21
EOF
cat > "$work/ws/hello/module.toml" <<'EOF'
[module]
name = "demo.hello"
version = "0.1"
main = "demo.Hello"
EOF
cat > "$work/ws/hello/src/main/java/demo/Hello.java" <<'EOF'
package demo;

public class Hello {
    public static void main(String[] args) {
        System.out.println("built by nabu");
    }
}
EOF
(
    cd "$work/ws"
    "$nabu" check
    "$nabu" build
    again=$("$nabu" build)
    case "$again" in *"up to date"*) ;; *) echo "smoke test: the second build should find nothing to do: $again" >&2; exit 1 ;; esac
    built=$(java -jar hello/target/nabu/demo.hello-0.1.jar)
    [ "$built" = "built by nabu" ] || { echo "smoke test: the jar said '$built'" >&2; exit 1; }
    "$nabu" clean
    [ ! -e hello/target/nabu ] || { echo "smoke test: clean left target/nabu" >&2; exit 1; }
)

echo "== a program, built to a native executable"
mkdir -p "$work/classes"
cat > "$work/Hello.java" <<'EOF'
public class Hello {
    public static void main(String[] args) {
        System.out.println("hello " + args.length);
    }
}
EOF
javac -d "$work/classes" "$work/Hello.java"
jar --create --file "$work/hello.jar" --main-class Hello -C "$work/classes" .
"$nabu" native-image -d "$work/out" -jar "$work/hello.jar"
actual=$("$work/out/$exe")
echo "the executable says: $actual"
[ "$actual" = "hello 0" ] || { echo "smoke test: expected 'hello 0'" >&2; exit 1; }
echo "smoke test passed"
