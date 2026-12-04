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
| `@Value` | getters, a constructor for all fields (a field with an initializer is not a parameter), `toString`, `equals` and `hashCode`, no setters; the class is `final` and the fields `private final` (`@NonFinal` keeps a field non-final) |
| `@With` | `withName(value)` returns `new C(...)` with that field replaced; it uses the constructor of all fields (for example from `@AllArgsConstructor`), so a final field with an initializer gets no `with` method |
| `@NonNull` | on a field: the generated constructors, setters and `with` methods throw `NullPointerException("name is marked non-null but is null")`; on a parameter: the method starts with that check (after `this(...)`/`super(...)`) |
| `@Slf4j`, `@XSlf4j`, `@Log4j2`, `@CommonsLog`, `@JBossLog`, `@Log`, `@Flogger` | a `private static final log` field made with the logger factory of that library (`@Log`: `java.util.logging`, by class name; `@Flogger`: `forEnclosingClass()`); the `topic` option is not supported |
| `@ToString`, `@EqualsAndHashCode` | `Name(field=value, ...)`, and `equals`/`hashCode` (with `canEqual` for a class that is not final) over the fields that are not static or transient; also made by `@Data` and `@Value`. Options: `exclude`, `of`, `onlyExplicitlyIncluded`, `callSuper`, `includeFieldNames`, and `.Exclude`/`.Include` on a field. The fields are read directly, not through the getters. An `equals`, `hashCode` or `toString` of your own is kept |
| `@Builder` | on a class (also a generic one), a constructor or a static method: `static NameBuilder builder()`, a nested `NameBuilder` with a method for each field or parameter and `build()`, and a constructor of all fields when the class has no constructor and no Lombok constructor annotation. Options `builderClassName`, `builderMethodName`, `buildMethodName`, `setterPrefix`, `toBuilder`; `@Builder.Default`; `@Singular` on a `List`, `Set`, `Collection` or `Map` (singular name from the annotation, or the plural without `s`/`ies`). It is added to the tree right after parsing, before the classes are entered. Not there: the `access` option, a builder on a record |
| `@Data` | getters, setters, and a constructor for the final fields without an initializer (unless the class has a constructor) |
| `@NoArgsConstructor` | a constructor without parameters |
| `@RequiredArgsConstructor` | a constructor for the final fields without an initializer |
| `@AllArgsConstructor` | a constructor for all fields (final fields with an initializer excepted) |
| `@Accessors` | `fluent`, `chain` and `prefix`, on the field or the class: names of getters, setters and `with` methods follow it, and a chained setter returns the object; a field without the prefix gets no accessors |
| `@SneakyThrows` | the body of the method is wrapped in `try { ... } catch (Throwable t) { throw <sneaky>(t); }` (the exceptions of the annotation, if given); the class gets a private helper `lombok$sneakyThrow`, so the code has no dependency on Lombok at run time |
| `@UtilityClass` | the class is `final`, its methods, fields and nested classes are `static`, and it gets a private constructor that throws |
| `@FieldDefaults` | `level` and `makeFinal` for the fields without an access modifier |
| `@Synchronized` | the body of the method is wrapped in `synchronized ($lock)` (`$LOCK` for a static method), a field that the class gets |
| `@Cleanup` | a local variable with `@Cleanup` is closed (`close()`, or the method of the annotation) in a `finally` after the rest of its block. Only the statements of blocks are looked at, not the bodies of `if`, `for` or `while` without braces |
| `val` | a local variable declared with `lombok.val` becomes `final var` (not in a `for` loop header) |
| `@Getter(lazy = true)` | on `private final T f = expr;`: the initializer moves to a method, the getter computes it on the first call (double-checked, under a lock) |
| `@StandardException` | the four constructors of an exception: `()`, `(String)`, `(Throwable)`, `(String, Throwable)` |
| `@Locked`, `@Locked.Read`, `@Locked.Write` | the method runs with a `Lock` (or the read/write lock of a `ReadWriteLock`) held; the field is `$lock` (`$LOCK` for a static method), or the field of the annotation |
| `@Delegate` | on a field: a method for each public instance method of its type and supertypes (not `Object`), forwarding to the field. `types` and `excludes` are supported. Methods with type parameters of their own are forwarded too; methods that the class has are skipped; the parameter types are those of the field type (`List<String>` gives `add(String)`) |
| `@SuperBuilder` | `NameBuilder<C, B>` that can be extended, with the private `NameBuilderImpl`, and a constructor that takes the builder; the superclass needs a `@SuperBuilder` too. `toBuilder` is not supported |
| `@ExtensionMethod` | `x.m(args)` where the type of `x` has no such method becomes `Ext.m(x, args)` for a static method of a class of the annotation, on the class or the classes around it. As in Lombok, the extension method wins over a method of the type itself (`suppressBaseMethods = true`, the default); with `suppressBaseMethods = false` the method of the type wins |
| `onMethod_`, `onConstructor_`, `onParam_` (also `onX = @__({...})`) | the annotations go on the generated methods, constructors and parameters |
| `@Helper` | on a local class: its methods can be called without a receiver in the rest of the block. Not in the operand of `!` or `-` |
| `@FieldNameConstants` | the nested class `Fields` (or the name of `innerTypeName`) with a `String` constant per non-static field; `asEnum = true` makes it an enum; `.Include` / `.Exclude` and `onlyExplicitlyIncluded` work |
| `@Builder` on a record | the components are the fields of the builder (`toBuilder`, `@Singular` on a component work); `access` gives the builder class and `builder()`/`toBuilder()` the access level; `@SuperBuilder(toBuilder = true)` adds `toBuilder()` |
| Lombok `var` | is the Java `var` |
| `@Tolerate` | a method or constructor with it does not exist for the handlers: `@Setter` and the like still generate a method of that name next to it |
| `@WithBy` | on the class or a field: `withXBy(transformer)` (`Function`, or `IntUnaryOperator`, `LongUnaryOperator`, `DoubleUnaryOperator`); the class needs a constructor with all the fields |
| `@Builder.ObtainVia` | `field`, `method` and `isStatic`: where `toBuilder` gets the value |
| `@CustomLog` and `lombok.config` | `lombok.config` files (from the directory of the source upwards, `config.stopBubbling`, `clear`, `+=`, `-=`) are read for `lombok.accessors.fluent/chain/prefix`, `lombok.log.fieldName`, `lombok.log.fieldIsStatic`, `lombok.log.custom.declaration` (for `@CustomLog`: `LoggerType FactoryType.method(TYPE|NAME|)`), `lombok.toString.includeFieldNames`, `lombok.toString.callSuper`, `lombok.equalsAndHashCode.callSuper`, `lombok.getter.noIsPrefix`, `lombok.nonNull.exceptionType`, `lombok.fieldDefaults.defaultPrivate/defaultFinal`, `lombok.toString.onlyExplicitlyIncluded`, `lombok.equalsAndHashCode.onlyExplicitlyIncluded`, `lombok.builder.className` (a pattern such as `Make*`), `lombok.fieldNameConstants.uppercase/prefix/suffix/innerTypeName/onlyExplicitlyIncluded`. Other keys are ignored |
| `@Jacksonized` | with `@Builder`: `@JsonDeserialize(builder = ...)` on the class and `@JsonPOJOBuilder(withPrefix = "")` on the builder (Jackson must be on the class path) |
| `access`, `staticName`, `force` | of `@NoArgsConstructor`, `@RequiredArgsConstructor` and `@AllArgsConstructor`; `@NonNull` fields are required arguments |

The members are in the class file: the handlers make them known to the type checker, and the lowering phase (`LombokCodeGenerator`) gives them their bodies (`return this.f;`, `this.f = p;`, and `super();` with the initializers of the fields and the assignments). A class with one of the constructor annotations has no default constructor of the compiler. A method that the class has itself is not replaced.

Not there yet: `toBuilder` for a `@SuperBuilder` whose superclass has no `toBuilder = true` (Lombok does not accept that either), an `@ExtensionMethod` call without a receiver (Lombok has no such thing), and the other keys of `lombok.config`. For these the `[annotation-processors]` of a module with only Java sources can run the real Lombok.

