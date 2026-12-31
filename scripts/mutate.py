#!/usr/bin/env python3
"""Test the tests: plant one fault at a time in the compiler and see that a test notices it (#378).

Runs on a copy of the project, never on the working copy. Every fault must make the tests of its area fail; one that
survives names a hole in the tests, or code nothing needs.

    python scripts/mutate.py                 all faults
    python scripts/mutate.py --only calls    the faults of one area (calls, rewrites, substitutions)
    python scripts/mutate.py --only rewrites --it ThreadsE2eIT
                                             what an integration test notices
    python scripts/mutate.py --check         only see that every fault still applies (no tests)

It needs the dependencies in the local Maven repository (run scripts/check.sh once) and takes a few minutes per area.
Exit code 0: every fault was noticed. 1: a fault survived or no longer applies. 2: the tests fail without any fault.
"""
import argparse
import pathlib
import shutil
import subprocess
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
BACKEND = "native-backend/src/main/java/io/github/potjerodekool/nabu/compiler/backend/native_llvm/"
BYTECODE = "compiler/src/main/java/io/github/potjerodekool/nabu/compiler/backend/bytecode/"
CALL_TARGETS = BACKEND + "CallTargets.java"
RUNTIME_CALLS = BYTECODE + "RuntimeCalls.java"
SUBSTITUTIONS = BYTECODE + "substitutions/JavaSubstitutions.java"
ENUM = BYTECODE + "substitutions/EnumSubstitution.java"
FILES = BYTECODE + "substitutions/FilesSubstitution.java"
FILE_COPY = BYTECODE + "runtime/FileCopySupport.java"
ATOMIC_INTS = BYTECODE + "substitutions/AtomicIntegerArraySubstitution.java"
BIG_INTEGER = BYTECODE + "substitutions/BigIntegerSubstitution.java"
BYTE_ACCESS = BYTECODE + "substitutions/ByteArrayAccessSubstitution.java"

# area -> Maven arguments that run its tests
AREAS = {
    "calls": ["-pl", "native-backend", "-am",
              "-Dtest=io.github.potjerodekool.nabu.compiler.backend.native_llvm.**.*Test"],
    "rewrites": ["-pl", "compiler", "-am", "-Dtest=io.github.potjerodekool.nabu.compiler.backend.bytecode.*Test"],
    "substitutions": ["-pl", "compiler", "-am",
                      "-Dtest=io.github.potjerodekool.nabu.compiler.backend.bytecode.substitutions.*Test"],
}

# (area, file, what it does, text, replacement). The text must occur exactly once.
FAULTS = [
    ("calls", CALL_TARGETS, "a virtual thread's constructor is not recognised",
     "i && i.bits() == 32", "i && i.bits() == 64"),
    ("calls", CALL_TARGETS, "a builder's thread constructor is missed when it is the last one looked at",
     "i + 2 < n; i++", "i + 3 < n; i++"),
    ("calls", CALL_TARGETS, "the stack size of a builder's thread constructor is taken for an int",
     "stack && stack.bits() == 64", "stack && stack.bits() == 32"),
    ("calls", CALL_TARGETS, "a thread constructor gets the wrong number of arguments",
     "return String.valueOf(n);", "return String.valueOf(n - 1);"),
    ("calls", CALL_TARGETS, "a plain constructor is not a constructor",
     'if (function.endsWith("_init")) {', 'if (function.endsWith("_init$")) {'),
    ("calls", CALL_TARGETS, "any suffix with a digit makes a constructor",
     "suffix.chars().allMatch(Character::isDigit)", "suffix.chars().anyMatch(Character::isDigit)"),
    ("calls", CALL_TARGETS, "the constructor of Thread in source code keeps its name",
     "|| THREAD_INIT_SOURCE.equals(fn)) {", ") {"),
    ("calls", CALL_TARGETS, "an array clone is dispatched virtually",
     "CallKind.SPECIAL, call.returnType()", "CallKind.VIRTUAL, call.returnType()"),
    ("calls", CALL_TARGETS, "the clone of an array named by its own type is kept",
     'fn.startsWith("[");', 'fn.startsWith("L");'),
    ("calls", CALL_TARGETS, "an array receiver is not seen as an array",
     'ptr.jvmDescriptor().startsWith("[")', 'ptr.jvmDescriptor().startsWith("L")'),

    ("rewrites", RUNTIME_CALLS, "the helpers themselves are rewritten",
     "if (classNode.name.startsWith(RUNTIME_PACKAGE)) {", "if (classNode.name.isEmpty()) {"),
    ("rewrites", RUNTIME_CALLS, "the receiver is missing from the descriptor of an instance helper",
     '"(L" + owner + ";" + desc.substring(1)', 'desc'),
    ("rewrites", RUNTIME_CALLS, "super.interrupt() is redirected into the override again",
     '&& ("interrupt".equals(name) ||', '&& ("interrupted".equals(name) ||'),
    ("rewrites", RUNTIME_CALLS, "a static call takes an instance redirect",
     "(call.getOpcode() == Opcodes.INVOKESTATIC) == redirect.isStatic()",
     "(call.getOpcode() != Opcodes.INVOKESTATIC) == redirect.isStatic()"),
    ("rewrites", RUNTIME_CALLS, "Thread.interruptLock is not rewritten",
     '"interruptLock".equals(field.name)', '"interruptlock".equals(field.name)'),
    ("rewrites", RUNTIME_CALLS, "the static Thread.blockedOn loses the order of its arguments",
     "method.instructions.insertBefore(call, new org.objectweb.asm.tree.InsnNode(Opcodes.SWAP));", ""),
    ("rewrites", RUNTIME_CALLS, "super.run() of a Thread subclass is not rewritten",
     '&& "run".equals(call.name)', '&& "start".equals(call.name)'),
    ("rewrites", RUNTIME_CALLS, "reading a thread local map writes it",
     "field.getOpcode() == Opcodes.GETFIELD;\n        final String name",
     "field.getOpcode() == Opcodes.PUTFIELD;\n        final String name"),
    ("rewrites", RUNTIME_CALLS, "a long argument in source code is taken for an int",
     "integer.bits() == 64", "integer.bits() == 32"),
    ("rewrites", RUNTIME_CALLS, "join(Duration) takes join(long)",
     "sort == Type.OBJECT && !(", "sort == Type.ARRAY && !("),
    ("rewrites", RUNTIME_CALLS, "the receiver is missing from a rewritten call in source code",
     'paramTypes.add(0, new IRType.Ptr(IRType.I8, "L" + redirect.owner() + ";"));', ""),
    ("rewrites", RUNTIME_CALLS, "a redirect names a helper that does not exist",
     'RESOURCE_SUPPORT, "classResource"),', 'RESOURCE_SUPPORT, "classResourc"),'),
    ("rewrites", RUNTIME_CALLS, "an overload takes the redirect of another",
     "&& redirect.name().equals(name) && redirect.desc().equals(desc))", "&& redirect.name().equals(name))"),
    ("rewrites", RUNTIME_CALLS, "super.interrupt() in source code is redirected",
     "call.callKind() == CallKind.SPECIAL && redirect.dispatches()",
     "call.callKind() == CallKind.VIRTUAL && redirect.dispatches()"),

    ("substitutions", SUBSTITUTIONS, 'a copied body still calls the substitution class',
     'call.owner = to;', 'call.owner = from;'),
    ("substitutions", SUBSTITUTIONS, 'a copied body still uses the fields of the substitution class',
     'field.owner = to;', 'field.owner = from;'),
    ("substitutions", SUBSTITUTIONS, 'a substituted native method stays native',
     'method.access &= ~Opcodes.ACC_NATIVE;', ''),
    ("substitutions", SUBSTITUTIONS, 'no class initializer is emptied',
     'EMPTY_CLINIT.contains(target.name)) {', 'EMPTY_CLINIT.isEmpty()) {'),
    ("substitutions", SUBSTITUTIONS, 'the constructors of ThreadGroup are not substituted',
     'SUBSTITUTED_CONSTRUCTORS.contains(target.name))) {', 'SUBSTITUTED_CONSTRUCTORS.isEmpty())) {'),
    ("substitutions", SUBSTITUTIONS, 'every constructor is substituted',
     'method.name.startsWith("<")', 'method.name.startsWith("<c")'),
    ("substitutions", SUBSTITUTIONS, 'a method with a covariant return type keeps its own body',
     '\n                        || covariantReturn(replacement, method, target, source))) {', ')) {'),
    ("substitutions", SUBSTITUTIONS, 'the address size of the target is wrong',
     'Opcodes.BIPUSH, 8', 'Opcodes.BIPUSH, 4'),
    ("substitutions", SUBSTITUTIONS, 'the page size of the target is not set',
     '"PAGE_SIZE".equals(field.name)', '"PAGE_SIZE0".equals(field.name)'),
    ("substitutions", ENUM, 'Enum.valueOf compares what toString gives',
     'constant.name().equals(name)', 'constant.toString().equals(name)'),
    ("substitutions", ENUM, 'Enum.valueOf of null is an unknown constant',
     'if (name == null) {', 'if (false) {'),

    ("substitutions", FILE_COPY, 'a file moved or copied onto itself is removed first',
     'if (isSameFile(source, to)) {\n            return target;\n        }\n        removeTarget(target, to, options);\n        if (Files',
     'removeTarget(target, to, options);\n        if (Files'),
    ("substitutions", FILE_COPY, 'what exists is replaced without being asked',
     'if (!replace) {',
     'if (false) {'),
    ("substitutions", FILE_COPY, 'a directory with entries at the target is not told apart',
     'to.isDirectory() ? new DirectoryNotEmptyException',
     'to.isFile() ? new DirectoryNotEmptyException'),
    ("substitutions", FILE_COPY, 'a directory cannot be copied',
     'if (Files.isDirectory(source)) {',
     'if (false) {'),
    ("substitutions", FILES, 'a deleted directory with entries is reported as another failure',
     'if (file.isDirectory()) {\n                throw new DirectoryNotEmptyException',
     'if (file.isFile()) {\n                throw new DirectoryNotEmptyException'),
    ("substitutions", FILES, 'appending overwrites',
     'return new FileOutputStream(file, append);',
     'return new FileOutputStream(file);'),
    ("substitutions", FILES, 'CREATE_NEW takes a file that is there',
     'if (createNew && file.exists()) {',
     'if (false) {'),
    ("substitutions", ATOMIC_INTS, 'getAndAdd returns the new value',
     'array[i] = (int) (old + delta);\n            return old;',
     'array[i] = (int) (old + delta);\n            return array[i];'),
    ("substitutions", ATOMIC_INTS, 'compareAndSet sets whatever is there',
     'if (array[i] == expectedValue) {\n                array[i] = newValue;\n                return true;',
     'if (true) {\n                array[i] = newValue;\n                return true;'),
    ("substitutions", BIG_INTEGER, 'the middle term of a product is wrong',
     '.subtract(high).subtract(low);',
     '.subtract(high);'),
    ("substitutions", BIG_INTEGER, 'the sign of a product is lost',
     'return sign < 0 ? product.negate() : product;',
     'return product;'),
    ("substitutions", BYTE_ACCESS, 'a big-endian int is read the other way round',
     '((in[inOfs] & 0xff) << 24) | ((in[inOfs + 1] & 0xff) << 16)',
     '((in[inOfs] & 0xff) << 16) | ((in[inOfs + 1] & 0xff) << 24)'),
    ("substitutions", BYTE_ACCESS, 'a long is written one byte short',
     'for (int i = 7; i >= 0; i--) {\n                out[outOfs++]',
     'for (int i = 7; i > 0; i--) {\n                out[outOfs++]'),
]


def read(path):
    return path.read_bytes().decode("utf-8", errors="replace")


def applies(tree, fault):
    """The text of the file with the fault planted, or None when the text to replace is not there exactly once."""
    _, file, _, old, new = fault
    text = read(tree / file)
    if "\r\n" in text:
        old, new = old.replace("\n", "\r\n"), new.replace("\n", "\r\n")
    return text.replace(old, new) if text.count(old) == 1 else None


def copy_project(target):
    """The tracked and the new files of the working copy, as they are now."""
    names = subprocess.run(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=ROOT,
                           check=True, capture_output=True).stdout.decode("utf-8").split("\0")
    for name in names:
        source = ROOT / name
        if name and source.is_file():
            (target / name).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target / name)


def run_tests(tree, area, log, integration=None):
    mvn = shutil.which("mvn")
    if mvn is None:
        sys.exit("mvn is not on the PATH")
    command = [mvn, "-o", "-B", "-q", "-Dmaven.javadoc.skip=true",
               "-Dsurefire.failIfNoSpecifiedTests=false", "-DfailIfNoTests=false"]
    if integration:
        command += ["verify", "-pl", "native-backend", "-am", "-Dtest=NoSuchTest", f"-Dit.test={integration}",
                    "-Dfailsafe.failIfNoSpecifiedTests=false"]
    else:
        command += ["test", "-DskipITs", *AREAS[area]]
    with open(log, "wb") as out:
        return subprocess.run(command, cwd=tree, stdout=out, stderr=subprocess.STDOUT).returncode


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--only", choices=sorted(AREAS), help="the faults of one area")
    parser.add_argument("--fault", help="only the faults whose description contains this text")
    parser.add_argument("--it", metavar="TESTS", help="let these integration tests of the native backend judge, "
                        "instead of the unit tests (FileSystemE2eIT,ThreadsE2eIT); minutes per fault")
    parser.add_argument("--check", action="store_true", help="only see that every fault applies")
    arguments = parser.parse_args()
    faults = [f for f in FAULTS if arguments.only in (None, f[0]) and (arguments.fault or "") in f[2]]

    stale = [f for f in faults if applies(ROOT, f) is None]
    for f in stale:
        print(f"STALE     {f[1].rsplit('/', 1)[1]}: {f[2]}")
    if arguments.check:
        print(f"{len(faults) - len(stale)} of {len(faults)} faults apply")
        return 1 if stale else 0

    with tempfile.TemporaryDirectory(prefix="nabu-mutate-", ignore_cleanup_errors=True) as directory:
        # a directory named nabu: some tests look for it
        tree = pathlib.Path(directory) / "nabu"
        log = pathlib.Path(directory) / "mvn.log"
        copy_project(tree)
        for area in sorted({f[0] for f in faults}):
            if run_tests(tree, area, log, arguments.it) != 0:
                print(read(log)[-4000:])
                print(f"the tests of '{area}' fail without any fault")
                return 2
        survived = []
        for fault in faults:
            if fault in stale:
                continue
            path = tree / fault[1]
            original = path.read_bytes()
            path.write_bytes(applies(tree, fault).encode("utf-8"))
            try:
                failed = run_tests(tree, fault[0], log, arguments.it) != 0
                compiled = "COMPILATION ERROR" not in read(log)
            finally:
                path.write_bytes(original)
            verdict = "noticed" if failed and compiled else "BROKEN" if failed else "SURVIVED"
            if verdict != "noticed":
                survived.append(fault)
            print(f"{verdict:<9} {fault[1].rsplit('/', 1)[1]}: {fault[2]}", flush=True)
        print(f"{len(faults) - len(stale) - len(survived)} noticed, {len(survived)} survived, {len(stale)} stale")
        return 1 if survived or stale else 0


if __name__ == "__main__":
    sys.exit(main())
