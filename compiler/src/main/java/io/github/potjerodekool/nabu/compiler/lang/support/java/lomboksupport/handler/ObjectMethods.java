package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.compiler.lang.support.java.JavaCompilerParser;
import io.github.potjerodekool.nabu.compiler.lang.support.java.JavaCompilerVisitor;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.lang.model.element.AnnotationValue;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ElementKind;
import io.github.potjerodekool.nabu.lang.model.element.VariableElement;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tree.CompilationUnit;
import io.github.potjerodekool.nabu.tree.TreeFilter;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;
import io.github.potjerodekool.nabu.tree.element.impl.CClassDeclaration;
import io.github.potjerodekool.nabu.type.ArrayType;
import io.github.potjerodekool.nabu.type.TypeKind;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * {@code toString}, {@code equals} and {@code hashCode} for {@code @ToString}, {@code @EqualsAndHashCode},
 * {@code @Data} and {@code @Value}. The methods are written as Java source and parsed, so that the resolver and the
 * rest of the compiler treat them as methods of the class (string concatenation, boxing, ...). The options
 * {@code exclude}, {@code of}, {@code onlyExplicitlyIncluded}, {@code callSuper} and {@code includeFieldNames} are
 * supported, with {@code .Exclude} and {@code .Include} on fields, and {@code canEqual} for a class that is not final.
 * The fields are read directly (Lombok uses the getters).
 */
final class ObjectMethods {

    private ObjectMethods() {
    }

    /** The options of {@code @ToString} / {@code @EqualsAndHashCode} on the class (the defaults when it is not there). */
    private record Options(List<String> exclude, List<String> of, boolean onlyExplicitlyIncluded, boolean callSuper,
                           boolean includeFieldNames) {
    }

    private static Options options(final ClassSymbol clazz, final String annotationName, final CompilerContext context) {
        final var config = io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokConfig.of(context, clazz);
        final var prefix = annotationName.equals("lombok.ToString") ? "lombok.toString" : "lombok.equalsAndHashCode";
        final var exclude = new ArrayList<String>();
        final var of = new ArrayList<String>();
        boolean only = config.bool(prefix + ".onlyExplicitlyIncluded", false);
        boolean callSuper = "CALL".equalsIgnoreCase(config.get(prefix + ".callSuper"));
        boolean includeFieldNames = config.bool("lombok.toString.includeFieldNames", true);
        for (final var mirror : clazz.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().asTypeElement() == null
                    || !annotationName.equals(mirror.getAnnotationType().asTypeElement().getQualifiedName())) {
                continue;
            }
            for (final var entry : mirror.getElementValues().entrySet()) {
                final var key = entry.getKey().getSimpleName();
                final Object value = entry.getValue().getValue();
                switch (key) {
                    case "exclude" -> strings(value, exclude);
                    case "of" -> strings(value, of);
                    case "onlyExplicitlyIncluded" -> only = Boolean.TRUE.equals(value);
                    case "callSuper" -> callSuper = Boolean.TRUE.equals(value);
                    case "includeFieldNames" -> includeFieldNames = !Boolean.FALSE.equals(value);
                    default -> {
                    }
                }
            }
        }
        return new Options(exclude, of, only, callSuper, includeFieldNames);
    }

    private static void strings(final Object value, final List<String> into) {
        if (value instanceof List<?> list) {
            list.forEach(item -> into.add(String.valueOf(item instanceof AnnotationValue v ? v.getValue() : item)));
        } else if (value != null) {
            into.add(value.toString());
        }
    }

    private static boolean annotated(final VariableElement field, final String annotationName) {
        return field.getAnnotationMirrors().stream()
                .anyMatch(mirror -> mirror.getAnnotationType().asTypeElement() != null
                        && annotationName.equals(mirror.getAnnotationType().asTypeElement().getQualifiedName().replace('$', '.')));
    }

    private static boolean callsSuper(final ClassSymbol clazz, final Options options) {
        // a superclass other than Object only takes part when callSuper = true
        return options.callSuper() && clazz.getSuperclass() != null
                && !"java.lang.Object".equals(String.valueOf(clazz.getSuperclass().getClassName()).replace('/', '.'));
    }

    static void addToString(final ClassDeclaration declaration,
                            final ClassSymbol clazz,
                            final CompilerContext context) {
        if (hasMethod(clazz, "toString", 0)) {
            return;
        }
        final var options = options(clazz, "lombok.ToString", context);
        final var fields = fields(clazz, options, "lombok.ToString");
        final var text = new StringBuilder("\"" + clazz.getSimpleName() + "(\"");
        boolean first = true;
        if (callsSuper(clazz, options)) {
            text.append(" + \"super=\" + super.toString()");
            first = false;
        }
        for (final var field : fields) {
            text.append(" + \"").append(first ? "" : ", ").append(options.includeFieldNames() ? field.getSimpleName() + "=" : "").append("\" + ");
            first = false;
            text.append(field.asType() instanceof ArrayType array
                    ? "java.util.Arrays." + (array.getComponentType().getKind().isPrimitive() ? "toString" : "deepToString")
                    + "(this." + field.getSimpleName() + ")"
                    : "this." + field.getSimpleName());
        }
        text.append(" + \")\"");
        add(declaration, clazz, context, "public java.lang.String toString() { return " + text + "; }");
    }

    static void addEqualsAndHashCode(final ClassDeclaration declaration,
                                     final ClassSymbol clazz,
                                     final CompilerContext context) {
        final var options = options(clazz, "lombok.EqualsAndHashCode", context);
        final var fields = fields(clazz, options, "lombok.EqualsAndHashCode");
        final var name = clazz.getSimpleName();
        final boolean canEqual = !clazz.hasFlag(Flags.FINAL);

        if (!hasMethod(clazz, "equals", 1)) {
            final var comparisons = fields.stream()
                    .map(field -> compare(field))
                    .collect(Collectors.joining(" && "));
            add(declaration, clazz, context, "public boolean equals(java.lang.Object o) { "
                    + "if (o == this) { return true; } "
                    + "if (!(o instanceof " + name + ")) { return false; } "
                    + name + " other = (" + name + ") o; "
                    + (canEqual ? "if (!other.canEqual(this)) { return false; } " : "")
                    + (callsSuper(clazz, options) ? "if (!super.equals(o)) { return false; } " : "")
                    + "return " + (comparisons.isEmpty() ? "true" : comparisons) + "; }");
            if (canEqual && !hasMethod(clazz, "canEqual", 1)) {
                add(declaration, clazz, context, "protected boolean canEqual(java.lang.Object other) { return other instanceof " + name + "; }");
            }
        }
        if (!hasMethod(clazz, "hashCode", 0)) {
            final var body = new StringBuilder("int result = 1; ");
            if (callsSuper(clazz, options)) {
                body.append("result = result * 59 + super.hashCode(); ");
            }
            for (final var field : fields) {
                body.append("result = result * 59 + ").append(hash(field)).append("; ");
            }
            add(declaration, clazz, context, "public int hashCode() { " + body + "return result; }");
        }
    }

    private static String compare(final VariableElement field) {
        final var a = "this." + field.getSimpleName();
        final var b = "other." + field.getSimpleName();
        return switch (field.asType().getKind()) {
            case DOUBLE -> "java.lang.Double.compare(" + a + ", " + b + ") == 0";
            case FLOAT -> "java.lang.Float.compare(" + a + ", " + b + ") == 0";
            case ARRAY -> "java.util.Arrays.deepEquals(new java.lang.Object[]{" + a + "}, new java.lang.Object[]{" + b + "})";
            default -> field.asType().getKind().isPrimitive()
                    ? a + " == " + b
                    : "java.util.Objects.equals(" + a + ", " + b + ")";
        };
    }

    private static String hash(final VariableElement field) {
        final var a = "this." + field.getSimpleName();
        final var kind = field.asType().getKind();
        return switch (kind) {
            case BOOLEAN -> "java.lang.Boolean.hashCode(" + a + ")";
            case BYTE -> "java.lang.Byte.hashCode(" + a + ")";
            case SHORT -> "java.lang.Short.hashCode(" + a + ")";
            case CHAR -> "java.lang.Character.hashCode(" + a + ")";
            case INT -> "java.lang.Integer.hashCode(" + a + ")";
            case LONG -> "java.lang.Long.hashCode(" + a + ")";
            case FLOAT -> "java.lang.Float.hashCode(" + a + ")";
            case DOUBLE -> "java.lang.Double.hashCode(" + a + ")";
            case ARRAY -> "java.util.Arrays.deepHashCode(new java.lang.Object[]{" + a + "})";
            default -> "java.util.Objects.hashCode(" + a + ")";
        };
    }

    private static List<VariableElement> fields(final ClassSymbol clazz, final Options options, final String annotationName) {
        return ElementFilter.fieldsIn(clazz.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC) && !field.hasFlag(Flags.TRANSIENT))
                .filter(field -> !field.getSimpleName().startsWith("$"))
                .filter(field -> options.of().isEmpty() || options.of().contains(field.getSimpleName()))
                .filter(field -> !options.exclude().contains(field.getSimpleName()))
                .filter(field -> !annotated(field, annotationName + ".Exclude"))
                .filter(field -> !options.onlyExplicitlyIncluded() || annotated(field, annotationName + ".Include"))
                .map(field -> (VariableElement) field)
                .toList();
    }

    private static boolean hasMethod(final ClassSymbol clazz,
                                     final String name,
                                     final int parameters) {
        return ElementFilter.methodsIn(LombokAccessUtils.declared(clazz)).stream()
                .anyMatch(method -> name.equals(method.getSimpleName()) && method.getParameters().size() == parameters);
    }

    /** Parses {@code source} as a method of a class, and gives the method (tree and symbol) to the class. */
    private static void add(final ClassDeclaration declaration,
                            final ClassSymbol clazz,
                            final CompilerContext context,
                            final String source) {
        if (!(declaration instanceof CClassDeclaration target)) {
            return;
        }
        final CompilationUnit unit;
        try {
            final var input = new ByteArrayInputStream(("class Snippet { " + source + " }").getBytes(StandardCharsets.UTF_8));
            unit = (CompilationUnit) JavaCompilerParser.parse(input).accept(new JavaCompilerVisitor(null, false));
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }

        final var module = clazz.getModuleElement();
        final var loader = context.getClassElementLoader();
        final var types = context.getTypes();
        final var builders = context.getElementBuilders();

        for (final var function : TreeFilter.methodsIn(unit.getClasses().getFirst().getEnclosedElements())) {
            final var executable = builders.executableElementBuilder()
                    .kind(ElementKind.METHOD)
                    .simpleName(function.getSimpleName())
                    .flags("canEqual".equals(function.getSimpleName()) ? Flags.PROTECTED : Flags.PUBLIC);
            switch (function.getSimpleName()) {
                case "toString" -> executable.returnType(loader.loadClass(module, "java.lang.String").asType());
                case "equals", "canEqual" -> executable.returnType(types.getPrimitiveType(TypeKind.BOOLEAN))
                        .parameter(builders.variableElementBuilder()
                                .kind(ElementKind.PARAMETER)
                                .simpleName("equals".equals(function.getSimpleName()) ? "o" : "other")
                                .type(loader.loadClass(module, "java.lang.Object").asType())
                                .build());
                default -> executable.returnType(types.getPrimitiveType(TypeKind.INT));
            }
            final var symbol = (Symbol) executable.build();
            clazz.addEnclosedElement(symbol);
            function.setMethodSymbol((io.github.potjerodekool.nabu.lang.model.element.ExecutableElement) symbol);
            target.enclosedElement(function);
        }
    }
}
