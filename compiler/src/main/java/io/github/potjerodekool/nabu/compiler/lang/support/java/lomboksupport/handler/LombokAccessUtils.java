package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokConfig;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokMembers;
import io.github.potjerodekool.nabu.lang.model.element.*;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tools.Constants;
import io.github.potjerodekool.nabu.type.TypeKind;
import io.github.potjerodekool.nabu.type.TypeMirror;
import io.github.potjerodekool.nabu.util.Types;

import java.util.List;
import java.util.Optional;

public class LombokAccessUtils {

    /**
     * The members of the class as the handlers see them: a member with {@code @Tolerate} does not exist for Lombok,
     * so a method of the same name does not stop it from generating one.
     */
    public static java.util.List<? extends io.github.potjerodekool.nabu.lang.model.element.Element> declared(
            final io.github.potjerodekool.nabu.lang.model.element.TypeElement type) {
        return type.getEnclosedElements().stream()
                .filter(element -> element.getAnnotationMirrors().stream().noneMatch(mirror ->
                        mirror.getAnnotationType().asTypeElement() != null
                                && "lombok.experimental.Tolerate".equals(mirror.getAnnotationType().asTypeElement().getQualifiedName())))
                .toList();
    }

    public static Optional<ExecutableElement> findMethod(final String methodName,
                                                         final TypeMirror returnType,
                                                         final List<TypeMirror> parameterTypes,
                                                         final TypeElement classDeclaration,
                                                         final Types types) {
        return ElementFilter.methodsIn(LombokAccessUtils.declared(classDeclaration)).stream()
                .filter(method -> methodName.equals(method.getSimpleName()))
                .filter(method -> {
                    if (method.getParameters().size() != parameterTypes.size()) {
                        return false;
                    } else {
                        final var count = method.getParameters().size();

                        for (int i = 0; i < count; i++) {
                            final var paramType = method.getParameters().get(i).asType();
                            final var expectedParamType = parameterTypes.get(i);
                            if (!types.isSameType(expectedParamType, paramType)) {
                                return false;
                            }
                        }

                        return true;
                    }
                })
                .filter(method -> types.isSameType(method.getReturnType(), returnType))
                .findFirst();
    }

    public static Optional<ExecutableElement> findGetterMethod(final String fieldName,
                                                               final TypeMirror fieldType,
                                                               final TypeElement classDeclaration,
                                                               final Types types) {
        final var getterName = createGetterName(fieldName, fieldType);

        return ElementFilter.methodsIn(LombokAccessUtils.declared(classDeclaration)).stream()
                .filter(method -> getterName.equals(method.getSimpleName()))
                .filter(method -> method.getParameters().isEmpty())
                .filter(method -> types.isSameType(method.getReturnType(), fieldType))
                .findFirst();
    }

    public static Optional<ExecutableElement> findSetterMethod(final String fieldName,
                                                               final TypeMirror fieldType,
                                                               final ClassSymbol classDeclaration,
                                                               final Types types) {
        final var setterName = createSetterName(fieldName);

        return ElementFilter.methodsIn(LombokAccessUtils.declared(classDeclaration)).stream()
                .filter(method -> setterName.equals(method.getSimpleName()))
                .filter(method -> method.getParameters().size() == 1)
                .filter(method -> types.isSameType(method.getParameters().getFirst().asType(), fieldType))
                .findFirst();
    }

    /** The options of {@code @Accessors}: on the field, or else on the class. */
    public record Accessors(boolean fluent, boolean chain, List<String> prefixes) {
        static final Accessors DEFAULT = new Accessors(false, false, List.of());
    }

    public static Accessors accessors(final VariableElement field, final CompilerContext context) {
        var annotation = findAccessors(field.getAnnotationMirrors());
        if (annotation == null && field.getEnclosingElement() != null) {
            annotation = findAccessors(field.getEnclosingElement().getAnnotationMirrors());
        }
        if (annotation == null) {
            // lombok.accessors.fluent / chain / prefix
            final var config = LombokConfig.of(context, field);
            final boolean configuredFluent = config.bool("lombok.accessors.fluent", false);
            return new Accessors(configuredFluent, config.bool("lombok.accessors.chain", configuredFluent), config.list("lombok.accessors.prefix"));
        }
        boolean fluent = false;
        Boolean chain = null;
        final var prefixes = new java.util.ArrayList<String>();
        for (final var entry : annotation.getElementValues().entrySet()) {
            final var name = entry.getKey().getSimpleName();
            final Object value = entry.getValue().getValue();
            if ("fluent".equals(name) && value instanceof Boolean b) {
                fluent = b;
            } else if ("chain".equals(name) && value instanceof Boolean b) {
                chain = b;
            } else if ("prefix".equals(name)) {
                if (value instanceof List<?> list) {
                    list.forEach(item -> prefixes.add(String.valueOf(item instanceof AnnotationValue v ? v.getValue() : item)));
                } else if (value != null) {
                    prefixes.add(value.toString());
                }
            }
        }
        return new Accessors(fluent, chain != null ? chain : fluent, prefixes);
    }

    private static AnnotationMirror findAccessors(final List<? extends AnnotationMirror> mirrors) {
        return mirrors.stream()
                .filter(mirror -> mirror.getAnnotationType().asTypeElement() != null
                        && "lombok.experimental.Accessors".equals(mirror.getAnnotationType().asTypeElement().getQualifiedName()))
                .findFirst()
                .orElse(null);
    }

    /**
     * The name of the field without its {@code @Accessors} prefix, or null when prefixes are given and the field has
     * none of them (then it gets no accessors).
     */
    public static String baseName(final VariableElement field, final CompilerContext context) {
        final var accessors = accessors(field, context);
        final var name = field.getSimpleName();
        if (accessors.prefixes().isEmpty()) {
            return name;
        }
        for (final var prefix : accessors.prefixes()) {
            if (!prefix.isEmpty() && name.startsWith(prefix) && name.length() > prefix.length()) {
                final var next = name.charAt(prefix.length());
                final var last = prefix.charAt(prefix.length() - 1);
                if (!Character.isLetter(last) || !Character.isLowerCase(next)) {
                    return Character.toLowerCase(next) + name.substring(prefix.length() + 1);
                }
            }
        }
        return null;
    }

    /** The name of the getter of the field, or null when the field gets none (see {@link #baseName}). */
    public static String getterName(final VariableElement field, final CompilerContext context) {
        final var base = baseName(field, context);
        if (base == null) {
            return null;
        }
        if (accessors(field, context).fluent()) {
            return base;
        }
        // lombok.getter.noIsPrefix: a boolean getter is getX, not isX
        return LombokConfig.of(context, field).bool("lombok.getter.noIsPrefix", false)
                ? createGetterName(base) : createGetterName(base, field.asType());
    }

    public static String setterName(final VariableElement field, final CompilerContext context) {
        final var base = baseName(field, context);
        if (base == null) {
            return null;
        }
        return accessors(field, context).fluent() ? base : createSetterName(base);
    }

    public static String withName(final VariableElement field, final CompilerContext context) {
        final var base = baseName(field, context);
        return base == null ? null : "with" + upperFirst(base);
    }

    public static String createGetterName(final String fieldName) {
        return "get" + upperFirst(fieldName);
    }

    /** {@code isName} for a field of the primitive type boolean, as Lombok does, {@code getName} for the rest. */
    public static String createGetterName(final String fieldName,
                                          final TypeMirror fieldType) {
        return fieldType != null && fieldType.getKind() == TypeKind.BOOLEAN
                ? "is" + upperFirst(fieldName)
                : createGetterName(fieldName);
    }

    public static String createSetterName(final String fieldName) {
        return "set" + upperFirst(fieldName);
    }

    private static String upperFirst(final String value) {
        final var first = Character.toUpperCase(value.charAt(0));

        if (value.length() == 1) {
            return Character.toString(first);
        } else {
            return first + value.substring(1);
        }
    }

    public static void addGetterMethod(final VariableElement field,
                                       final long accessLevel,
                                       final TypeElement classSymbol,
                                       final CompilerContext compilerContext) {
        final var builder = compilerContext.getElementBuilders().executableElementBuilder();

        final var getterName = getterName(field, compilerContext);

        final var getter = (Symbol) builder
                .returnType(field.asType())
                .simpleName(getterName)
                .kind(ElementKind.METHOD)
                .flags(accessLevel)
                .build();

        classSymbol.addEnclosedElement(getter);
        LombokMembers.of(compilerContext).register((ExecutableElement) getter,
                new LombokMembers.Member(LombokMembers.Kind.GETTER, List.of(field)));
    }

    public static void addSetterMethod(final VariableElement field,
                                       final long accessLevel,
                                       final ClassSymbol classDeclaration,
                                       final CompilerContext compilerContext) {
        final var types = compilerContext.getTypes();

        final var parameterBuilder = compilerContext.getElementBuilders().variableElementBuilder();
        final var parameter = parameterBuilder.kind(ElementKind.PARAMETER)
                .simpleName(field.getSimpleName())
                .type(field.asType())
                .build();


        final var executableElementBuilder = compilerContext.getElementBuilders().executableElementBuilder();

        final var setterName = setterName(field, compilerContext);
        // with chain = true the setter returns the object itself
        final var chain = accessors(field, compilerContext).chain();

        final var setter = (Symbol) executableElementBuilder
                .returnType(chain ? classDeclaration.asType() : types.getNoType(TypeKind.VOID))
                .simpleName(setterName)
                .kind(ElementKind.METHOD)
                .flags(accessLevel)
                .parameter(parameter)
                .build();

        classDeclaration.addEnclosedElement(setter);
        LombokMembers.of(compilerContext).register((ExecutableElement) setter,
                new LombokMembers.Member(LombokMembers.Kind.SETTER, List.of(field)));
    }

    public static void addWithMethod(final VariableElement field,
                                     final long accessLevel,
                                     final ClassSymbol classSymbol,
                                     final CompilerContext compilerContext) {
        final var parameter = compilerContext.getElementBuilders().variableElementBuilder()
                .kind(ElementKind.PARAMETER)
                .simpleName(field.getSimpleName())
                .type(field.asType())
                .build();

        final var method = (Symbol) compilerContext.getElementBuilders().executableElementBuilder()
                .returnType(classSymbol.asType())
                .simpleName(withName(field, compilerContext))
                .kind(ElementKind.METHOD)
                .flags(accessLevel)
                .parameter(parameter)
                .build();

        classSymbol.addEnclosedElement(method);
        LombokMembers.of(compilerContext).register((ExecutableElement) method,
                new LombokMembers.Member(LombokMembers.Kind.WITH, List.of(field)));
    }

    /**
     * A constructor that takes {@code fields} (in this order) and assigns them; the body is made by the code generator
     * of the lowering phase.
     */
    public static void addConstructor(final List<? extends VariableElement> fields,
                                      final ClassSymbol classSymbol,
                                      final CompilerContext compilerContext) {
        addConstructor(fields, classSymbol, compilerContext, Flags.PUBLIC);
    }

    public static void addConstructor(final List<? extends VariableElement> fields,
                                      final ClassSymbol classSymbol,
                                      final CompilerContext compilerContext,
                                      final long access) {
        addConstructor(fields, classSymbol, compilerContext, access, LombokMembers.Kind.CONSTRUCTOR);
    }

    static void addConstructor(final List<? extends VariableElement> fields,
                               final ClassSymbol classSymbol,
                               final CompilerContext compilerContext,
                               final long access,
                               final LombokMembers.Kind kind) {
        final var types = compilerContext.getTypes();
        final var builder = compilerContext.getElementBuilders().executableElementBuilder();
        final var constructor = (Symbol) builder
                .kind(ElementKind.CONSTRUCTOR)
                .simpleName(Constants.INIT)
                .returnType(types.getNoType(TypeKind.VOID))
                .flags(access)
                .parameters(kind == LombokMembers.Kind.FORCED_CONSTRUCTOR ? List.of() : fields.stream()
                        .map(field -> (VariableElement) compilerContext.getElementBuilders().variableElementBuilder()
                                .kind(ElementKind.PARAMETER)
                                .type(field.asType())
                                // not the name of the field: the initializers of the class that run in this
                                // constructor use that name, and the IR generation finds a parameter first
                                .simpleName("p$" + field.getSimpleName())
                                .build())
                        .toList())
                .build();

        classSymbol.addEnclosedElement(constructor);
        LombokMembers.of(compilerContext).register((ExecutableElement) constructor,
                new LombokMembers.Member(kind, List.copyOf(fields)));
    }

    /** The value of an option of an annotation on the class (an enum constant as its name), or null. */
    public static Object option(final ClassSymbol clazz,
                                final String annotationName,
                                final String key) {
        for (final var mirror : clazz.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().asTypeElement() == null
                    || !annotationName.equals(mirror.getAnnotationType().asTypeElement().getQualifiedName())) {
                continue;
            }
            for (final var entry : mirror.getElementValues().entrySet()) {
                if (key.equals(entry.getKey().getSimpleName())) {
                    final var value = entry.getValue();
                    return value instanceof EnumAttribute enumAttribute
                            ? enumAttribute.getValue().getSimpleName()
                            : value.getValue();
                }
            }
        }
        return null;
    }

    /** The access of a generated constructor or factory: the {@code access} option of the annotation. */
    public static long accessOption(final ClassSymbol clazz,
                                    final String annotationName) {
        return switch (String.valueOf(option(clazz, annotationName, "access"))) {
            case "PROTECTED" -> Flags.PROTECTED;
            case "PACKAGE" -> 0;
            case "PRIVATE" -> Flags.PRIVATE;
            default -> Flags.PUBLIC;
        };
    }

    /**
     * The constructor of a Lombok constructor annotation: with {@code access}, and with {@code staticName} a private
     * constructor and a static factory method of that name.
     */
    public static void addConstructorFor(final ClassSymbol clazz,
                                         final String annotationName,
                                         final List<? extends VariableElement> fields,
                                         final CompilerContext compilerContext) {
        final var access = accessOption(clazz, annotationName);
        final var staticName = option(clazz, annotationName, "staticName");
        if (staticName instanceof String name && !name.isEmpty()) {
            addConstructor(fields, clazz, compilerContext, Flags.PRIVATE);
            addStaticFactory(name, fields, access, clazz, compilerContext);
        } else {
            addConstructor(fields, clazz, compilerContext, access);
        }
    }

    private static void addStaticFactory(final String name,
                                         final List<? extends VariableElement> fields,
                                         final long access,
                                         final ClassSymbol clazz,
                                         final CompilerContext compilerContext) {
        final var factory = (Symbol) compilerContext.getElementBuilders().executableElementBuilder()
                .kind(ElementKind.METHOD)
                .simpleName(name)
                .returnType(clazz.asType())
                .flags(access | Flags.STATIC)
                .parameters(fields.stream()
                        .map(field -> (VariableElement) compilerContext.getElementBuilders().variableElementBuilder()
                                .kind(ElementKind.PARAMETER)
                                .type(field.asType())
                                .simpleName("p$" + field.getSimpleName())
                                .build())
                        .toList())
                .build();
        clazz.addEnclosedElement(factory);
        LombokMembers.of(compilerContext).register((ExecutableElement) factory,
                new LombokMembers.Member(LombokMembers.Kind.STATIC_FACTORY, List.copyOf(fields)));
    }

    /** The fields that {@code @RequiredArgsConstructor} takes: final fields and {@code @NonNull} fields without initializer. */
    public static List<VariableElement> requiredFields(final ClassSymbol classSymbol,
                                                       final CompilerContext compilerContext) {
        return instanceFields(classSymbol, false, compilerContext).stream()
                .filter(field -> field.isFinal() || field.getAnnotationMirrors().stream()
                        .anyMatch(mirror -> mirror.getAnnotationType().asTypeElement() != null
                                && "lombok.NonNull".equals(mirror.getAnnotationType().asTypeElement().getQualifiedName())))
                .toList();
    }

    /** The non-static fields; with {@code skipInitializedFinals} the final fields that have an initializer are left out. */
    public static List<VariableElement> instanceFields(final ClassSymbol classSymbol,
                                                       final boolean onlyFinal,
                                                       final CompilerContext compilerContext) {
        final var members = LombokMembers.of(compilerContext);
        return ElementFilter.fieldsIn(classSymbol.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC))
                .filter(field -> !members.isInitializedFinal(classSymbol, field.getSimpleName()))
                .filter(field -> !onlyFinal || field.isFinal())
                .map(field -> (VariableElement) field)
                .toList();
    }
}
