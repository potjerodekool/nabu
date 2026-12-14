---
layout: page
title: Open world (experimental)
---

A native executable made by the [LLVM backend]({{ site.baseurl }}/backends/llvm/) is a **closed world**: it contains the classes the build could reach from `main`, and nothing else. A plugin that is dropped next to the program after the build cannot be in it.

The **open world** mode closes that gap in a small way. The runtime then also contains a **bytecode interpreter**. A class that was not part of the build, but that exists as a `.class` file or in a jar on a search path, is loaded at run time and executed by the interpreter.

<div class="callout callout-warning" markdown="1">
**Experimental.** The bridge between the compiled program and the interpreter passes primitives, strings, arrays and objects (as handles, see below). The interpreter has its own representation of strings and objects, not the object model of the compiled program, so the bridge converts at the border. What the interpreter itself can run is described in [Bytecode interpreter and JIT]({{ site.baseurl }}/backends/llvm/interpreter/).
</div>

## Building a program with the interpreter

Set the system property `nabu.interpreter=true` in the JVM that runs the compiler. The linker then adds `nabu_interpreter.c` and `nabu_classfile.c` to the runtime of the executable. With `nabu-native-image` that is an option of the compiler's JVM:

```
NABU_JAVA_OPTS=-Dnabu.interpreter=true nabu-native-image -cp app.jar com.acme.Main
```

With Maven, put it in `MAVEN_OPTS` (or in the `argLine` of the build). Without the property nothing of this is linked, and `Class.forName` of a class that is not in the program throws `ClassNotFoundException`, as before.

## Calling a class that is not there at build time

The program declares a class with a `native` method that the runtime binds. The package and the name must be exactly these:

```java
package org.nabu.interp;

public class Interp {
    /** Calls the static method "int method(int, int)" of a class found on NABU_CLASSPATH. */
    public static native int callStaticInt(String className, String method, int a, int b);
    /** Calls any static method; the arguments and the result are boxed. */
    public static native Object callStatic(String className, String method, String descriptor, Object... args);
    /** Creates an object of the class (the result is a handle). */
    public static native Object newObject(String className, String descriptor, Object... args);
    /** Calls an instance method of a handle. */
    public static native Object invoke(Object target, String method, String descriptor, Object... args);
}
```

```java
public class Main {
    public static void main(String[] args) throws Exception {
        // plugin.Adder was compiled separately and is not known to the build
        System.out.println(org.nabu.interp.Interp.callStaticInt("plugin.Adder", "combine", 5, 4));
        System.out.println(Class.forName("plugin.Adder").getName());
        try {
            Class.forName("plugin.Missing");
        } catch (ClassNotFoundException e) {
            System.out.println("missing");
        }
    }
}
```

At run time, tell the executable where to look:

```
NABU_CLASSPATH=/path/to/plugin-classes ./main      # Linux and macOS
set NABU_CLASSPATH=C:\path\to\plugin-classes & main.exe   # Windows: entries are separated by ;
```

`NABU_CLASSPATH` is a list of **directories and jars** (separator `:`, on Windows `;`). Classes are read from the directories and from the entries of the jars (stored or deflated; the runtime has its own zip reader). `META-INF/services/<interface>` files in directories and in jars are read for `ServiceLoader`.

What happens:

| Call | Result |
|---|---|
| `Class.forName("plugin.Adder")` | the class is loaded from `NABU_CLASSPATH` and the call returns its `Class` object |
| `Interp.callStaticInt(class, method, a, b)` | the class is loaded and the method is executed by the interpreter; the static initializer of the class runs at its first call |
| a name that is not in the program and not on `NABU_CLASSPATH` | `ClassNotFoundException` |
| a method that does not exist or has another signature | `NoSuchMethodException` |

The example is `OpenWorldInterpreterE2eIT` in the `native-backend` module: it prints `46`, `missing` and `plugin.Adder`.

## Strings, arrays and objects

`callStatic`, `newObject` and `invoke` take the JVM descriptor of the method (`(Ljava/lang/String;I)Ljava/lang/String;`) and the arguments as an `Object[]`:

| Parameter or result | In the compiled program |
|---|---|
| primitive (`I`, `J`, `D`, `Z`, `C`, ...) | the box (`Integer`, `Long`, `Double`, ...); a primitive result is boxed |
| `String` | a `String` |
| `Object` | a box, a `String`, `null`, or a handle |
| array of a primitive, `String[]` | the array (a `String[]` is copied in both directions, its elements converted; other arrays are passed on as they are) |
| any other object | a handle: the object the interpreter made. The program cannot look inside it, it can only pass it back to `invoke` or `callStatic` |

An exception in the interpreted code reaches the program as an exception of the same class when the program has that class (`IllegalStateException`, `ArrayIndexOutOfBoundsException` and the other exceptions the runtime throws itself), with its message, so `getMessage()` works. Another class arrives as a `RuntimeException` whose message is `class: message`. The usual JDK exceptions (`IllegalArgumentException`, `NoSuchElementException`, `IOException` and so on) also exist inside the interpreter, so a plugin can throw, catch and extend them. Example:

```java
Object greeter = Interp.newObject("plugin.Greeter", "(Ljava/lang/String;)V", "Hello");
String text = (String) Interp.invoke(greeter, "greet", "(Ljava/lang/String;)Ljava/lang/String;", "World");
```

## Security and modules

- **No sandbox.** A plugin on `NABU_CLASSPATH` runs with the full rights of the process: it can read files, open sockets and start threads like the program itself. Only put code there that you would also link into the program.
- **No JPMS.** Plugins are found on the class path; a `module-info.class` is ignored and module boundaries are not enforced.

## Limitations

- Objects of the interpreter stay **handles**: the compiled program cannot read their fields or call them except through `invoke`. The JDK exception classes the interpreter makes up (about forty, with `getMessage`, `getCause`, `toString`) have no stack trace.
- The interpreter runs the **program of the plugin**, not the JDK: for the JDK it has its own natives (`String`, `StringBuilder`, `Math`, `Integer`, collections and so on, see [the interpreter page]({{ site.baseurl }}/backends/llvm/interpreter/#the-jdk-in-the-interpreter)). Code that needs more of the JDK than that fails with `interp: unknown method …` on standard error.
- The [JIT]({{ site.baseurl }}/backends/llvm/interpreter/#the-jit) only exists on Linux and macOS, and only when `libnabu_jit` is found at run time.
- Interpreted code is much slower than compiled code (the JIT narrows that for numeric loops).
