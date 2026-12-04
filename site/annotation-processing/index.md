---
layout: page
title: Annotation Processing
---

The Nabu compiler implements the **JSR-269** annotation processing API (`javax.annotation.processing`), giving it surprisingly complete support for running standard annotation processors — including Lombok-style handlers and real-world processors like Hibernate's `hibernate-jpamodelgen` and MapStruct.

## Location

The implementation lives in `compiler/src/main/java/io/github/potjerodekool/nabu/compiler/annotation/processing/`.

## Key classes

- **`JavacProcessingEnvironment`** — implements `javax.annotation.processing.ProcessingEnvironment`; bundles `Messager`, `JavacFiler`, `JavacElements`, and `JavacTypes`. `getSourceVersion()` returns `RELEASE_17`. Its `round(rootElements, processorStates)` drives `processor.process(annotations, roundEnvironment)`.
- **`JavacFiler`** — implements `Filer`; tracks generated source/class files (via file-object close callbacks), resolves modules/packages from `/`-separated names, and clears sets each round.
- **`JavacElements`** / **`JavacTypes`** — wrap Nabu element/type utilities and bridge to `javax.lang.model` via `ElementWrapperFactory` / `TypeWrapperFactory`.
- **`JavacRoundEnvironment`** — implements `RoundEnvironment`; `getElementsAnnotatedWith` scans root elements' annotation mirrors.
- **`JavacMessager`** — forwards diagnostics to the compiler's `DiagnosticListener`.
- **`ProcessorState`** — pairs a `Processor` with the `TypeElement`s of its supported annotation types.

Wrapper packages provide `JTypeElement`, `JPackageElement`, `JVariableElement`, `JExecutableElement`, `JTypeParameterElement`, `JModuleElement`, and the type wrappers (`JDeclaredType`, `JPrimitiveType`, `JExecutableType`, `JArrayType`, `JTypeVariable`, `JWildcardType`, etc.).

## How processors run

The driver (`NabuCompiler.runAnnotationProcessors`) follows this flow:

1. **`resolveClasses`** wraps class symbols as `TypeElement`s.
2. **`findAnnotationProcessors`** uses `ServiceLoader.load(Processor.class, classLoader)` (classloader from `ANNOTATION_PROCESSOR_PATH`, else `CLASS_PATH`).
3. **`createProcessingEnvironment`** wires up the Javac utilities.
4. `processor.init(env)` is called, creating one `ProcessorState` per processor.
5. Rounds are repeated: `round()` runs processors → the filer's generated source files are read → the generated files are parsed and entered → `prepareForRound()` clears the sets — until nothing new is generated.

## Lombok-style handlers

The real Lombok is a javac plugin and does not run in the Nabu compiler. Instead the compiler has handlers of its own for some Lombok annotations. They are on when a jar with `Automatic-Module-Name: lombok` is on the class path, and apply to Java sources (`.java`) that the Nabu compiler compiles (a module with Nabu sources; a module with only Java sources is compiled by `javac`, where the real Lombok can be named in `[annotation-processors]`).

| Annotation | What the class gets |
|---|---|
| `@Getter` | a getter for each field (`isX` for a `boolean`), with the access level of `@Getter(AccessLevel.…)`; on a single field: a getter for that field |
| `@Setter` | a setter for each field that is not `final`; on a single field: a setter for that field |
| `@Value` | getters, a constructor for all fields (a field with an initializer is not a parameter), `toString`, `equals` and `hashCode`, no setters; the class is not made `final` and the fields are not made `private final` |
| `@With` | `withName(value)` returns `new C(...)` with that field replaced; it uses the constructor of all fields (for example from `@AllArgsConstructor`), so a final field with an initializer gets no `with` method |
| `@NonNull` | on a field: the generated constructors, setters and `with` methods throw `NullPointerException("name is marked non-null but is null")`; not yet on parameters of your own methods |
| `@Slf4j`, `@XSlf4j`, `@Log4j2`, `@CommonsLog`, `@JBossLog`, `@Log` | a `private static final log` field made with the logger factory of that library (`@Log`: `java.util.logging`, by class name); the `topic` option is not supported |
| `@ToString`, `@EqualsAndHashCode` | `Name(field=value, ...)`, and `equals`/`hashCode` over the fields that are not static or transient (also made by `@Data` and `@Value`). Not there: `canEqual`, the fields of a superclass, `exclude`/`of`/`callSuper` and the other options; an `equals`, `hashCode` or `toString` of your own is kept |
| `@Builder` (on a class) | `static NameBuilder builder()`, a nested `NameBuilder` with a method for each field and `build()`, and a constructor of all fields when the class has no constructor and no Lombok constructor annotation. It is added to the tree right after parsing, before the classes are entered. Not there: generic classes, `@Builder` on a constructor or method, `@Singular`, `@Builder.Default`, the options (`builderClassName`, `toBuilder`, ...) |
| `@Data` | getters, setters, and a constructor for the final fields without an initializer (unless the class has a constructor) |
| `@NoArgsConstructor` | a constructor without parameters |
| `@RequiredArgsConstructor` | a constructor for the final fields without an initializer |
| `@AllArgsConstructor` | a constructor for all fields (final fields with an initializer excepted) |

The members are in the class file: the handlers make them known to the type checker, and the lowering phase (`LombokCodeGenerator`) gives them their bodies (`return this.f;`, `this.f = p;`, and `super();` with the initializers of the fields and the assignments). A class with one of the constructor annotations has no default constructor of the compiler. A method that the class has itself is not replaced.

Not there yet: `@Builder` on a constructor or method, `@NonNull` on parameters, `@Accessors`, `@Flogger`, `@CustomLog`, `@UtilityClass`, `@SneakyThrows`, annotations on a field (`@Getter` on one field), and the `{ ... }` instance initializer blocks of a class with a generated constructor. For these the `[annotation-processors]` of a module with only Java sources can run the real Lombok.

