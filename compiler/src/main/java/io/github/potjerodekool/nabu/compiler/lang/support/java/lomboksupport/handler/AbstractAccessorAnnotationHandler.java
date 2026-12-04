package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.VariableSymbol;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.lang.model.element.EnumAttribute;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ExecutableElement;
import io.github.potjerodekool.nabu.lang.model.element.VariableElement;
import io.github.potjerodekool.nabu.type.TypeMirror;

import java.util.Map;
import java.util.Optional;

public abstract class AbstractAccessorAnnotationHandler extends AbstractAnnotationHandler {

    @Override
    public void handle(final ClassSymbol classSymbol) {
        final var fields = ElementFilter.fieldsIn(classSymbol.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC))
                .filter(this::appliesTo)
                .toList();

        fields.forEach(field -> {
            final var accessorName = accessorName(field);
            if (accessorName != null && findAccessorMethod(accessorName, field.asType(), classSymbol).isEmpty()) {
                final var accessLevel = accessLevel(field, classSymbol);
                addAccessorMethod(field, accessLevel, classSymbol);
            }
        });
    }

    @Override
    public void handle(final VariableSymbol field,
                       final ClassSymbol classSymbol) {
        if (!appliesTo(field)) {
            return;
        }
        final var accessorName = accessorName(field);
        if (accessorName != null && findAccessorMethod(accessorName, field.asType(), classSymbol).isEmpty()) {
            final var accessLevel = accessLevel(field, classSymbol);
            addAccessorMethod(field, accessLevel, classSymbol);
        }
    }

    /** Whether the accessor is made for this (non-static) field. */
    protected boolean appliesTo(final VariableElement field) {
        return true;
    }

    /** The name of the accessor method of the field, null when the field gets none (@Accessors prefixes). */
    protected abstract String accessorName(VariableElement field);

    /** Finds a method of the class with this name (the name of the accessor, see {@link #accessorName}). */
    protected abstract Optional<ExecutableElement> findAccessorMethod(final String accessorName,
                                                                     final TypeMirror fieldType,
                                                                     final ClassSymbol classDeclaration);

    protected abstract void addAccessorMethod(final VariableElement field,
                           final long accessLevel,
                           final ClassSymbol classDeclaration);


    protected String upperFirst(final String value) {
        final var first = Character.toUpperCase(value.charAt(0));

        if (value.length() == 1) {
            return Character.toString(first);
        } else {
            return first + value.substring(1);
        }
    }

    protected long accessLevel(final VariableElement field,
                               final ClassSymbol classDeclaration) {
        final var annotationName = getAnnotationName();

        var annotationOptional = findAnnotation(annotationName, field);

        if (annotationOptional.isEmpty()) {
            annotationOptional = findAnnotation(annotationName, classDeclaration);
        }

        if (annotationOptional.isEmpty()) {
            // not on the field or the class: the accessors of @Data are public
            return Flags.PUBLIC;
        }

        final var annotation = annotationOptional.get();
        final var values = annotation.getElementValues();
        final var valueOptional = values.entrySet().stream()
                .filter(it -> it.getKey().getSimpleName().equals("value"))
                .map(Map.Entry::getValue)
                .findFirst();

        if (valueOptional.isPresent()) {
            // AccessLevel is an enum: the value of the annotation is the enum constant
            final var attribute = valueOptional.get();
            final var accessLevelName = attribute instanceof EnumAttribute enumAttribute
                    ? enumAttribute.getValue().getSimpleName()
                    : "PUBLIC";

            return switch (accessLevelName) {
                case "PROTECTED" -> Flags.PROTECTED;
                case "PACKAGE" -> 0;
                case "PRIVATE" -> Flags.PRIVATE;
                default -> Flags.PUBLIC;
            };
        } else {
            return Flags.PUBLIC;
        }


    }
}
