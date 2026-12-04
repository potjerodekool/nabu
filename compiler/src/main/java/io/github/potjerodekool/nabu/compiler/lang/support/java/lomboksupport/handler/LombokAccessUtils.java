package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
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

    public static Optional<ExecutableElement> findMethod(final String methodName,
                                                         final TypeMirror returnType,
                                                         final List<TypeMirror> parameterTypes,
                                                         final TypeElement classDeclaration,
                                                         final Types types) {
        return ElementFilter.methodsIn(classDeclaration.getEnclosedElements()).stream()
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

        return ElementFilter.methodsIn(classDeclaration.getEnclosedElements()).stream()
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

        return ElementFilter.methodsIn(classDeclaration.getEnclosedElements()).stream()
                .filter(method -> setterName.equals(method.getSimpleName()))
                .filter(method -> method.getParameters().size() == 1)
                .filter(method -> types.isSameType(method.getParameters().getFirst().asType(), fieldType))
                .findFirst();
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

        final var getterName = createGetterName(field.getSimpleName(), field.asType());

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

        final var setterName = createSetterName(field.getSimpleName());

        final var setter = (Symbol) executableElementBuilder
                .returnType(types.getNoType(TypeKind.VOID))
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
                .simpleName("with" + upperFirst(field.getSimpleName()))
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
        final var types = compilerContext.getTypes();
        final var builder = compilerContext.getElementBuilders().executableElementBuilder();
        final var constructor = (Symbol) builder
                .kind(ElementKind.CONSTRUCTOR)
                .simpleName(Constants.INIT)
                .returnType(types.getNoType(TypeKind.VOID))
                .flags(Flags.PUBLIC)
                .parameters(fields.stream()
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
                new LombokMembers.Member(LombokMembers.Kind.CONSTRUCTOR, List.copyOf(fields)));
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
