package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport;

import io.github.potjerodekool.nabu.compiler.lang.support.java.JavaCompilerParser;
import io.github.potjerodekool.nabu.compiler.lang.support.java.JavaCompilerVisitor;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.tree.CompilationUnit;
import io.github.potjerodekool.nabu.tree.Tree;
import io.github.potjerodekool.nabu.tree.TreeFilter;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;
import io.github.potjerodekool.nabu.tree.element.Kind;
import io.github.potjerodekool.nabu.tree.element.impl.CClassDeclaration;
import io.github.potjerodekool.nabu.tree.expression.ExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.FieldAccessExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.IdentifierTree;
import io.github.potjerodekool.nabu.tree.expression.PrimitiveTypeTree;
import io.github.potjerodekool.nabu.tree.expression.TypeApplyTree;
import io.github.potjerodekool.nabu.tree.expression.ArrayTypeTree;
import io.github.potjerodekool.nabu.tree.expression.WildcardExpressionTree;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

/**
 * {@code @Builder} on a class. Unlike the other handlers this works on the tree of the source file right after parsing,
 * before the classes are entered: the builder is a nested class, and a class that is added at that moment gets its
 * symbol and its members from the normal phases. The members are written as Java source and parsed.
 *
 * <p>The class gets {@code static NameBuilder builder()}, the nested {@code NameBuilder} with a method for each field
 * and {@code build()}, and, when the class has no constructor and no other Lombok constructor annotation, a constructor
 * of all fields that {@code build()} calls. Not supported: generic classes, {@code @Builder} on a constructor or method,
 * {@code @Singular}, {@code @Builder.Default}, and the options of the annotation.
 */
public final class LombokBuilder {

    private static final List<String> CONSTRUCTOR_ANNOTATIONS = List.of(
            "AllArgsConstructor", "NoArgsConstructor", "RequiredArgsConstructor", "Value", "Data");

    private LombokBuilder() {
    }

    public static void apply(final CompilationUnit unit) {
        final var lombokImported = unit.getImportItems().stream()
                .anyMatch(item -> item.getQualified() != null && item.getQualified().toString().startsWith("lombok."));
        for (final var declaration : unit.getClasses()) {
            visit(declaration, lombokImported);
        }
    }

    private static void visit(final ClassDeclaration declaration,
                              final boolean lombokImported) {
        for (final var member : List.copyOf(declaration.getEnclosedElements())) {
            if (member instanceof ClassDeclaration nested) {
                visit(nested, lombokImported);
            }
        }
        if (declaration instanceof CClassDeclaration target
                && declaration.getKind() == Kind.CLASS
                && declaration.getTypeParameters().isEmpty()
                && hasBuilder(declaration, lombokImported)) {
            addBuilder(target);
        }
    }

    private static boolean hasBuilder(final ClassDeclaration declaration,
                                      final boolean lombokImported) {
        return declaration.getModifiers().getAnnotations().stream()
                .map(annotation -> annotation.getName().toString())
                .anyMatch(name -> "lombok.Builder".equals(name) || (lombokImported && "Builder".equals(name)));
    }

    private static boolean has(final ClassDeclaration declaration,
                               final String simpleName) {
        return declaration.getModifiers().getAnnotations().stream()
                .map(annotation -> annotation.getName().toString())
                .anyMatch(name -> name.equals(simpleName) || name.equals("lombok." + simpleName));
    }

    private static void addBuilder(final CClassDeclaration target) {
        final var name = target.getSimpleName();
        final var builderName = name + "Builder";
        final var alreadyThere = TreeFilter.classesIn(target.getEnclosedElements()).stream()
                .anyMatch(nested -> builderName.equals(nested.getSimpleName()));
        if (alreadyThere) {
            return;
        }

        final var fields = TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC))
                // a final field with an initializer cannot be set
                .filter(field -> !(field.hasFlag(Flags.FINAL) && field.getValue() != null))
                .toList();

        final var source = new StringBuilder();
        source.append("public static ").append(builderName).append(" builder() { return new ").append(builderName).append("(); }\n");

        final boolean ownsConstructor = !TreeFilter.constructorsIn(target.getEnclosedElements()).stream()
                .allMatch(constructor -> constructor.getLineNumber() < 0)
                || CONSTRUCTOR_ANNOTATIONS.stream().anyMatch(annotation -> has(target, annotation));
        if (!ownsConstructor) {
            source.append(name).append("(")
                    .append(fields.stream().map(f -> text(f.getVariableType()) + " " + f.getName().getName()).collect(Collectors.joining(", ")))
                    .append(") { ")
                    .append(fields.stream().map(f -> "this." + f.getName().getName() + " = " + f.getName().getName() + ";").collect(Collectors.joining(" ")))
                    .append(" }\n");
        }

        source.append("public static class ").append(builderName).append(" {\n");
        for (final var field : fields) {
            source.append("private ").append(text(field.getVariableType())).append(' ').append(field.getName().getName()).append(";\n");
        }
        source.append(builderName).append("() { }\n");
        for (final var field : fields) {
            final var fieldName = field.getName().getName();
            source.append("public ").append(builderName).append(' ').append(fieldName).append('(')
                    .append(text(field.getVariableType())).append(' ').append(fieldName)
                    .append(") { this.").append(fieldName).append(" = ").append(fieldName).append("; return this; }\n");
        }
        source.append("public ").append(name).append(" build() { return new ").append(name).append('(')
                .append(fields.stream().map(f -> "this." + f.getName().getName()).collect(Collectors.joining(", ")))
                .append("); }\n");
        source.append("}\n");

        final CompilationUnit snippet;
        try {
            final var input = new ByteArrayInputStream(("class Snippet {\n" + source + "}").getBytes(StandardCharsets.UTF_8));
            snippet = (CompilationUnit) JavaCompilerParser.parse(input).accept(new JavaCompilerVisitor(null, false));
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
        for (final Tree member : List.copyOf(snippet.getClasses().getFirst().getEnclosedElements())) {
            target.enclosedElement(member);
        }
    }

    /** The source text of a type tree. */
    static String text(final Tree type) {
        return switch (type) {
            case PrimitiveTypeTree primitive -> primitive.getKind().name().toLowerCase();
            case IdentifierTree identifier -> identifier.getName();
            case FieldAccessExpressionTree access -> text(access.getSelected()) + "." + access.getField().getName();
            case TypeApplyTree apply -> text(apply.getClazz()) + "<"
                    + apply.getTypeParameters().stream().map(LombokBuilder::text).collect(Collectors.joining(", ")) + ">";
            case ArrayTypeTree array -> text(array.getComponentType()) + "[]".repeat(Math.max(1, array.getDimensions().size()));
            case WildcardExpressionTree wildcard -> switch (wildcard.getBoundKind()) {
                case EXTENDS -> "? extends " + text(wildcard.getBound());
                case SUPER -> "? super " + text(wildcard.getBound());
                default -> "?";
            };
            case ExpressionTree other -> other.toString();
            default -> type.toString();
        };
    }
}
