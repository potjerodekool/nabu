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

import io.github.potjerodekool.nabu.tree.TypeParameterTree;
import io.github.potjerodekool.nabu.tree.expression.AnnotationTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CBlockStatementTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CReturnStatementTree;
import io.github.potjerodekool.nabu.tree.element.Function;
import java.util.ArrayList;
import java.util.regex.Pattern;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

/**
 * {@code @Builder}. Unlike the other handlers this works on the tree of the source file right after parsing,
 * before the classes are entered: the builder is a nested class, and a class that is added at that moment gets its
 * symbol and its members from the normal phases. The members are written as Java source and parsed.
 *
 * <p>On a class (also a generic one), a constructor or a static method. The class gets {@code static NameBuilder builder()}
 * and the nested {@code NameBuilder} with a method for each field (or parameter) and {@code build()}; when the class has
 * no constructor and no other Lombok constructor annotation, a constructor of all fields that {@code build()} calls.
 * Supported: {@code builderClassName}, {@code builderMethodName}, {@code buildMethodName}, {@code setterPrefix},
 * {@code toBuilder}, {@code @Builder.Default} and {@code @Singular} on a {@code List}, {@code Set}, {@code Collection}
 * or {@code Map} (the singular name is the {@code @Singular("name")}, or the plural without its {@code s}/{@code ies}).
 * Also {@code access} and a record (its components are the fields).
 */
public final class LombokBuilder {

    private static final List<String> CONSTRUCTOR_ANNOTATIONS = List.of(
            "AllArgsConstructor", "NoArgsConstructor", "RequiredArgsConstructor", "Value", "Data");

    private LombokBuilder() {
    }

    /** A field of the class, or a parameter of the constructor or method, that is set through the builder. */
    private record Item(String name, Tree typeTree, String type, boolean hasDefault, Tree defaultValue,
                        String singularKind, String singularName, List<String> typeArguments,
                        AnnotationTree obtainVia) {
    }

    /** The lombok.config of the file that is being handled (the builders are made while parsing, on one thread per file). */
    private static final ThreadLocal<LombokConfig> CONFIG = ThreadLocal.withInitial(() -> LombokConfig.EMPTY);

    public static void apply(final CompilationUnit unit, final String fileName) {
        CONFIG.set(fileName != null ? LombokConfig.forFile(fileName) : LombokConfig.EMPTY);
        try {
            apply(unit);
        } finally {
            CONFIG.remove();
        }
    }

    private static void apply(final CompilationUnit unit) {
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
        if (!(declaration instanceof CClassDeclaration target)
                || (declaration.getKind() != Kind.CLASS && declaration.getKind() != Kind.RECORD)) {
            return;
        }

        final var onClass = LombokTrees.annotation(declaration.getModifiers().getAnnotations(), "Builder", lombokImported);
        if (onClass != null) {
            if (declaration.getKind() == Kind.RECORD) {
                addRecordBuilder(target, onClass, lombokImported);
            } else {
                addClassBuilder(target, onClass, lombokImported);
            }
        }
        if (declaration.getKind() == Kind.RECORD) {
            return;
        }
        final var superBuilder = LombokTrees.annotation(declaration.getModifiers().getAnnotations(), "SuperBuilder", lombokImported);
        if (superBuilder != null) {
            addSuperBuilder(target, superBuilder, lombokImported);
        }
        // @Builder on a constructor or a static method
        for (final var member : List.copyOf(declaration.getEnclosedElements())) {
            if (member instanceof Function function
                    && (function.getKind() == Kind.CONSTRUCTOR || function.getKind() == Kind.METHOD)) {
                final var annotation = LombokTrees.annotation(function.getModifiers().getAnnotations(), "Builder", lombokImported);
                if (annotation != null) {
                    addFunctionBuilder(target, function, annotation, lombokImported);
                }
            }
        }
    }

    private static boolean has(final ClassDeclaration declaration,
                               final String simpleName) {
        return declaration.getModifiers().getAnnotations().stream()
                .map(annotation -> annotation.getName().toString())
                .anyMatch(name -> name.equals(simpleName) || name.equals("lombok." + simpleName));
    }

    /** The value of {@code key = value} in the arguments of the annotation (literals are printed without quotes), or null. */
    private static String option(final AnnotationTree annotation,
                                 final String key) {
        final var text = annotation.getArguments().stream().map(LombokTrees::argumentText)
                .collect(Collectors.joining(", "));
        final var matcher = Pattern.compile("\\b" + key + "\\s*=\\s*\"?([^\",]*)\"?").matcher(text);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    static String typeParameters(final List<TypeParameterTree> parameters, final boolean withBounds) {
        if (parameters.isEmpty()) {
            return "";
        }
        return "<" + parameters.stream().map(parameter -> parameter.getIdentifier().getName()
                + (withBounds && !parameter.getTypeBound().isEmpty()
                ? " extends " + parameter.getTypeBound().stream().map(LombokBuilder::text).collect(Collectors.joining(" & "))
                : "")).collect(Collectors.joining(", ")) + ">";
    }

    private static Item item(final String name,
                             final Tree typeTree,
                             final List<? extends AnnotationTree> annotations,
                             final Tree value,
                             final boolean lombokImported) {
        final var type = text(typeTree);
        final boolean hasDefault = value != null && annotations.stream()
                .map(annotation -> annotation.getName().toString())
                .anyMatch(n -> n.equals("Builder.Default") || n.equals("lombok.Builder.Default"));
        String kind = null;
        String singularName = null;
        List<String> typeArguments = List.of();
        final var singular = LombokTrees.annotation(annotations, "Singular", lombokImported);
        if (singular != null && typeTree instanceof TypeApplyTree apply) {
            final var raw = text(apply.getClazz());
            kind = switch (raw) {
                case "List", "java.util.List", "Collection", "java.util.Collection" -> "list";
                case "Set", "java.util.Set" -> "set";
                case "Map", "java.util.Map" -> "map";
                default -> null;
            };
            typeArguments = apply.getTypeParameters().stream().map(LombokBuilder::text).toList();
            final var explicit = singular.getArguments().stream().map(LombokTrees::argumentText)
                    .filter(text -> !text.isBlank()).findFirst().orElse(null);
            singularName = explicit != null ? explicit.replaceAll("^value\\s*=\\s*", "") : singularOf(name);
            if (kind != null && typeArguments.size() != ("map".equals(kind) ? 2 : 1)) {
                kind = null;
            }
        }
        final var obtainVia = annotations.stream()
                .filter(annotation -> annotation.getName().toString().equals("Builder.ObtainVia")
                        || annotation.getName().toString().equals("lombok.Builder.ObtainVia"))
                .findFirst().orElse(null);
        return new Item(name, typeTree, type, hasDefault, value, kind, singularName, typeArguments, obtainVia);
    }

    private static String singularOf(final String plural) {
        if (plural.endsWith("ies") && plural.length() > 3) {
            return plural.substring(0, plural.length() - 3) + "y";
        }
        if (plural.endsWith("s") && plural.length() > 1) {
            return plural.substring(0, plural.length() - 1);
        }
        return null;
    }

    private static void addClassBuilder(final CClassDeclaration target,
                                        final AnnotationTree annotation,
                                        final boolean lombokImported) {
        final var name = target.getSimpleName();
        final var fields = TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC))
                .map(field -> item(field.getName().getName(), field.getVariableType(), field.getAnnotations(),
                        field.getValue(), lombokImported))
                // a final field with an initializer cannot be set, unless @Builder.Default
                .filter(item -> item.hasDefault() || !isFinalWithValue(target, item.name()))
                .toList();

        final boolean ownsConstructor = !TreeFilter.constructorsIn(target.getEnclosedElements()).stream()
                .allMatch(constructor -> constructor.getLineNumber() < 0)
                || CONSTRUCTOR_ANNOTATIONS.stream().anyMatch(candidate -> has(target, candidate));
        final var constructor = new StringBuilder();
        if (!ownsConstructor) {
            constructor.append(name).append("(")
                    .append(fields.stream().map(f -> f.type() + " " + f.name()).collect(Collectors.joining(", ")))
                    .append(") { ")
                    .append(fields.stream().map(f -> "this." + f.name() + " = " + f.name() + ";").collect(Collectors.joining(" ")))
                    .append(" }\n");
        }

        final var parameters = target.getTypeParameters();
        emit(target, annotation, name, name + typeParameters(parameters, false), name + "Builder",
                typeParameters(parameters, true), typeParameters(parameters, false), "new " + name + typeArgumentsOrDiamond(parameters) + "(",
                fields, "true".equals(option(annotation, "toBuilder")), constructor.toString(), true);
    }

    /** {@code @Builder} on a record: the components are the fields of the builder. */
    private static void addRecordBuilder(final CClassDeclaration target,
                                         final AnnotationTree annotation,
                                         final boolean lombokImported) {
        final var canonical = TreeFilter.constructorsIn(target.getEnclosedElements()).stream()
                .filter(constructor -> constructor.hasFlag(Flags.COMPACT_RECORD_CONSTRUCTOR))
                .findFirst();
        if (canonical.isEmpty()) {
            return;
        }
        final var name = target.getSimpleName();
        final var items = canonical.get().getParameters().stream()
                .map(parameter -> item(parameter.getName().getName(), parameter.getVariableType(),
                        parameter.getAnnotations(), null, lombokImported))
                .toList();
        final var parameters = target.getTypeParameters();
        emit(target, annotation, name, name + typeParameters(parameters, false), name + "Builder",
                typeParameters(parameters, true), typeParameters(parameters, false),
                "new " + name + typeArgumentsOrDiamond(parameters) + "(",
                items, "true".equals(option(annotation, "toBuilder")), "", true);
    }

    private static String typeArgumentsOrDiamond(final List<TypeParameterTree> parameters) {
        return parameters.isEmpty() ? "" : "<>";
    }

    private static boolean isFinalWithValue(final CClassDeclaration target,
                                            final String fieldName) {
        return TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .anyMatch(field -> field.getName().getName().equals(fieldName)
                        && field.hasFlag(Flags.FINAL) && field.getValue() != null);
    }

    private static void addFunctionBuilder(final CClassDeclaration target,
                                           final Function function,
                                           final AnnotationTree annotation,
                                           final boolean lombokImported) {
        final boolean constructor = function.getKind() == Kind.CONSTRUCTOR;
        if (!constructor && (!function.hasFlag(Flags.STATIC) || function.getReturnType() == null
                || !function.getTypeParameters().isEmpty())) {
            return;
        }
        if (constructor && !target.getTypeParameters().isEmpty()) {
            return;
        }
        final var items = function.getParameters().stream()
                .map(parameter -> item(parameter.getName().getName(), parameter.getVariableType(),
                        parameter.getAnnotations(), null, lombokImported))
                .toList();
        final var name = target.getSimpleName();
        final String returnType;
        final String call;
        final String builderName;
        if (constructor) {
            returnType = name;
            call = "new " + name + "(";
            builderName = name + "Builder";
        } else {
            returnType = text(function.getReturnType());
            call = name + "." + function.getSimpleName() + "(";
            final var simple = returnType.substring(returnType.lastIndexOf('.') + 1);
            builderName = Character.toUpperCase(simple.charAt(0)) + simple.substring(1).replaceAll("<.*", "") + "Builder";
        }
        emit(target, annotation, name, returnType, builderName, "", "", call, items, false, "", false);
    }

    private static void emit(final CClassDeclaration target,
                             final AnnotationTree annotation,
                             final String className,
                             final String builtType,
                             final String defaultBuilderName,
                             final String declaredParameters,
                             final String usedParameters,
                             final String callStart,
                             final List<Item> items,
                             final boolean toBuilder,
                             final String constructorSource,
                             final boolean classLevel) {
        final var configuredName = option(annotation, "builderClassName");
        // lombok.builder.className: a pattern in which * is the name of the built type
        final var pattern = CONFIG.get().get("lombok.builder.className");
        final var builderName = configuredName != null ? configuredName
                : pattern != null && pattern.contains("*") && defaultBuilderName.endsWith("Builder")
                ? pattern.replace("*", defaultBuilderName.substring(0, defaultBuilderName.length() - "Builder".length()))
                : defaultBuilderName;
        final var builderMethod = optionOr(annotation, "builderMethodName", "builder");
        final var buildMethod = optionOr(annotation, "buildMethodName", "build");
        final var setterPrefix = optionOr(annotation, "setterPrefix", "");
        final var access = accessModifier(option(annotation, "access"));

        final var alreadyThere = TreeFilter.classesIn(target.getEnclosedElements()).stream()
                .anyMatch(nested -> builderName.equals(nested.getSimpleName()));
        if (alreadyThere) {
            return;
        }

        final var generic = usedParameters;
        final var self = builderName + generic;
        final var host = new StringBuilder();
        if (!builderMethod.isEmpty()) {
            host.append(access).append("static ").append(declaredParameters.isEmpty() ? "" : declaredParameters + " ")
                    .append(self).append(' ').append(builderMethod).append("() { return new ").append(builderName)
                    .append(generic.isEmpty() ? "" : "<>").append("(); }\n");
        }
        host.append(constructorSource);
        if (toBuilder) {
            host.append(access).append(self).append(" toBuilder() { return new ").append(builderName)
                    .append(generic.isEmpty() ? "" : "<>").append("()");
            for (final var item : items) {
                host.append('.').append(setterName(setterPrefix, item.name()))
                        .append('(').append(obtain(item, className)).append(')');
            }
            host.append("; }\n");
        }
        for (final var item : items) {
            if (item.hasDefault()) {
                host.append("private static ").append(declaredParameters.isEmpty() ? "" : declaredParameters + " ")
                        .append(item.type()).append(" $default$").append(item.name()).append("() { return null; }\n");
            }
        }

        final var source = new StringBuilder();
        source.append(access).append("static class ").append(builderName).append(declaredParameters).append(" {\n");
        for (final var item : items) {
            if (item.singularKind() == null) {
                source.append("private ").append(item.type()).append(' ').append(item.name()).append(";\n");
                if (item.hasDefault()) {
                    source.append("private boolean ").append(item.name()).append("$set;\n");
                }
            } else if ("map".equals(item.singularKind())) {
                source.append("private java.util.ArrayList<").append(item.typeArguments().get(0)).append("> ").append(item.name()).append("$key;\n");
                source.append("private java.util.ArrayList<").append(item.typeArguments().get(1)).append("> ").append(item.name()).append("$value;\n");
            } else {
                source.append("private java.util.ArrayList<").append(item.typeArguments().get(0)).append("> ").append(item.name()).append(";\n");
            }
        }
        source.append(builderName).append("() { }\n");
        for (final var item : items) {
            addSetters(source, item, self, setterPrefix, "this");
        }
        source.append("public ").append(builtType).append(' ').append(buildMethod).append("() {\n");
        final var arguments = new ArrayList<String>();
        for (final var item : items) {
            arguments.add(buildValue(source, item, className, usedParameters, "this"));
        }
        source.append("return ").append(callStart).append(String.join(", ", arguments)).append(");\n}\n");
        source.append("}\n");

        final var members = parse(host + "\n" + source);
        for (final var member : members) {
            target.enclosedElement(member);
            if (member instanceof Function function && function.getSimpleName().startsWith("$default$")) {
                final var field = items.stream()
                        .filter(item -> ("$default$" + item.name()).equals(function.getSimpleName()))
                        .findFirst().orElseThrow();
                final var body = (CBlockStatementTree) function.getBody();
                body.getStatements().clear();
                body.getStatements().add(new CReturnStatementTree((ExpressionTree) field.defaultValue()));
            }
        }
        if (classLevel && has(target, "Jacksonized")) {
            jacksonized(target, className, builderName);
        }
        // the initializer of a @Builder.Default field moved to its $default$ method
        if (classLevel) {
            for (final var item : items) {
                if (item.hasDefault()) {
                    TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                            .filter(field -> field.getName().getName().equals(item.name()))
                            .forEach(field -> field.setValue(null));
                }
            }
        }
    }

    /** {@code @Jacksonized}: Jackson uses the builder to deserialize the class. */
    private static void jacksonized(final CClassDeclaration target, final String className, final String builderName) {
        final var onClass = parse("@com.fasterxml.jackson.databind.annotation.JsonDeserialize(builder = " + className + "." + builderName
                + ".class) class Snippet2 { }");
        final var onBuilder = parse("@com.fasterxml.jackson.databind.annotation.JsonPOJOBuilder(withPrefix = \"\", buildMethodName = \"build\") class Snippet3 { }");
        target.getModifiers().getAnnotations().addAll(((ClassDeclaration) onClass.getFirst()).getModifiers().getAnnotations());
        for (final var member : target.getEnclosedElements()) {
            if (member instanceof ClassDeclaration nested && builderName.equals(nested.getSimpleName())) {
                nested.getModifiers().getAnnotations().addAll(((ClassDeclaration) onBuilder.getFirst()).getModifiers().getAnnotations());
            }
        }
    }

    /**
     * {@code @SuperBuilder}: builders that can be extended. The class gets a constructor that takes its builder, a
     * {@code builder()} method and the abstract {@code NameBuilder<C, B>} (with the fields of the class), and the
     * private {@code NameBuilderImpl} that makes the object. The superclass has to have a {@code @SuperBuilder} too;
     * its builder is the class that the new builder extends. {@code toBuilder = true} adds {@code toBuilder()} and
     * {@code $fillValuesFrom}; the superclass needs {@code toBuilder = true} too.
     */
    private static void addSuperBuilder(final CClassDeclaration target,
                                        final AnnotationTree annotation,
                                        final boolean lombokImported) {
        final var name = target.getSimpleName();
        final var builderName = name + "Builder";
        final var implName = name + "BuilderImpl";
        if (TreeFilter.classesIn(target.getEnclosedElements()).stream().anyMatch(nested -> builderName.equals(nested.getSimpleName()))) {
            return;
        }
        final var items = TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC))
                .map(field -> item(field.getName().getName(), field.getVariableType(), field.getAnnotations(), field.getValue(), lombokImported))
                .filter(item -> item.hasDefault() || !isFinalWithValue(target, item.name()))
                .toList();

        String parentBuilder = null;
        if (target.getExtending() != null) {
            final var parent = text(target.getExtending()).replaceAll("<.*", "");
            final var simple = parent.substring(parent.lastIndexOf('.') + 1);
            parentBuilder = parent + "." + simple + "Builder<C, B>";
        }

        final var host = new StringBuilder();
        host.append("protected ").append(name).append('(').append(builderName).append("<?, ?> b) {\n");
        if (parentBuilder != null) {
            host.append("super(b);\n");
        }
        for (final var item : items) {
            if (item.singularKind() == null) {
                host.append("this.").append(item.name()).append(" = ").append(buildValue(host, item, name, "", "b")).append(";\n");
            } else {
                final var value = buildValue(host, item, name, "", "b");
                host.append("this.").append(item.name()).append(" = ").append(value).append(";\n");
            }
        }
        host.append("}\n");
        host.append("public static ").append(builderName).append("<?, ?> builder() { return new ").append(implName).append("(); }\n");
        final boolean toBuilder = "true".equals(option(annotation, "toBuilder"));
        if (toBuilder) {
            host.append("public ").append(builderName).append("<?, ?> toBuilder() { return new ").append(implName)
                    .append("().$fillValuesFrom").append(name).append("(this); }\n");
        }
        for (final var item : items) {
            if (item.hasDefault()) {
                host.append("private static ").append(item.type()).append(" $default$").append(item.name()).append("() { return null; }\n");
            }
        }

        final var source = new StringBuilder();
        source.append("public static abstract class ").append(builderName).append("<C extends ").append(name).append(", B extends ")
                .append(builderName).append("<C, B>>").append(parentBuilder != null ? " extends " + parentBuilder : "").append(" {\n");
        for (final var item : items) {
            if (item.singularKind() == null) {
                source.append(item.type()).append(' ').append(item.name()).append(";\n");
                if (item.hasDefault()) {
                    source.append("boolean ").append(item.name()).append("$set;\n");
                }
            } else if ("map".equals(item.singularKind())) {
                source.append("java.util.ArrayList<").append(item.typeArguments().get(0)).append("> ").append(item.name()).append("$key;\n");
                source.append("java.util.ArrayList<").append(item.typeArguments().get(1)).append("> ").append(item.name()).append("$value;\n");
            } else {
                source.append("java.util.ArrayList<").append(item.typeArguments().get(0)).append("> ").append(item.name()).append(";\n");
            }
        }
        for (final var item : items) {
            addSetters(source, item, "B", "", "self()");
        }
        if (toBuilder) {
            // every class has its own name: a method with the same name in the subclass would be an overload that
            // the `super.` call of the subclass could run into
            source.append("protected B $fillValuesFrom").append(name).append("(C instance) {\n");
            if (parentBuilder != null) {
                final var parent = text(target.getExtending()).replaceAll("<.*", "");
                source.append("super.$fillValuesFrom").append(parent.substring(parent.lastIndexOf('.') + 1)).append("(instance);\n");
            }
            source.append(name).append(" source = (").append(name).append(") instance;\n");
            for (final var item : items) {
                fillFrom(source, item);
            }
            source.append("return self();\n}\n");
        }
        source.append("protected abstract B self();\npublic abstract C build();\n}\n");
        source.append("private static final class ").append(implName).append(" extends ").append(builderName).append("<").append(name)
                .append(", ").append(implName).append("> {\n")
                .append("private ").append(implName).append("() { }\n")
                .append("protected ").append(implName).append(" self() { return this; }\n")
                .append("public ").append(name).append(" build() { return new ").append(name).append("(this); }\n}\n");

        for (final var member : parse(host + "\n" + source)) {
            target.enclosedElement(member);
            if (member instanceof Function function && function.getSimpleName().startsWith("$default$")) {
                final var field = items.stream()
                        .filter(item -> ("$default$" + item.name()).equals(function.getSimpleName()))
                        .findFirst().orElseThrow();
                final var body = (CBlockStatementTree) function.getBody();
                body.getStatements().clear();
                body.getStatements().add(new CReturnStatementTree((ExpressionTree) field.defaultValue()));
            }
        }
        for (final var item : items) {
            if (item.hasDefault()) {
                TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                        .filter(field -> field.getName().getName().equals(item.name()))
                        .forEach(field -> field.setValue(null));
            }
        }
    }

    /** Statements that copy the value of the item from {@code source} to the builder (for {@code toBuilder}). */
    private static void fillFrom(final StringBuilder out, final Item item) {
        final var name = item.name();
        if (item.singularKind() == null) {
            out.append("this.").append(name).append(" = source.").append(name).append(";\n");
            if (item.hasDefault()) {
                out.append("this.").append(name).append("$set = true;\n");
            }
        } else if ("map".equals(item.singularKind())) {
            final var key = item.typeArguments().get(0);
            final var value = item.typeArguments().get(1);
            out.append("if (source.").append(name).append(" != null) {\nthis.").append(name).append("$key = new java.util.ArrayList<")
                    .append(key).append(">();\nthis.").append(name).append("$value = new java.util.ArrayList<").append(value)
                    .append(">();\nfor (java.util.Map.Entry<").append(key).append(", ").append(value).append("> entry : source.")
                    .append(name).append(".entrySet()) {\nthis.").append(name).append("$key.add(entry.getKey());\nthis.")
                    .append(name).append("$value.add(entry.getValue());\n}\n}\n");
        } else {
            final var element = item.typeArguments().get(0);
            out.append("if (source.").append(name).append(" != null) {\nthis.").append(name).append(" = new java.util.ArrayList<")
                    .append(element).append(">();\nthis.").append(name).append(".addAll(source.").append(name).append(");\n}\n");
        }
    }

    /** The value of the item for {@code toBuilder}: the field, or what {@code @Builder.ObtainVia} says. */
    private static String obtain(final Item item, final String className) {
        if (item.obtainVia() != null) {
            final var field = option(item.obtainVia(), "field");
            final var method = option(item.obtainVia(), "method");
            final boolean isStatic = "true".equals(option(item.obtainVia(), "isStatic"));
            if (field != null && !field.isEmpty()) {
                return "this." + field;
            }
            if (method != null && !method.isEmpty()) {
                return isStatic ? className + "." + method + "(this)" : "this." + method + "()";
            }
        }
        return "this." + item.name();
    }

    /** The modifiers (with a trailing space) of an {@code access} option such as {@code AccessLevel.PACKAGE}. */
    private static String accessModifier(final String option) {
        if (option == null) {
            return "public ";
        }
        return switch (option.substring(option.lastIndexOf('.') + 1).trim()) {
            case "PRIVATE" -> "private ";
            case "PROTECTED" -> "protected ";
            case "PACKAGE" -> "";
            default -> "public ";
        };
    }

    private static String optionOr(final AnnotationTree annotation, final String key, final String fallback) {
        final var value = option(annotation, key);
        return value != null ? value : fallback;
    }

    private static String setterName(final String prefix, final String name) {
        return prefix.isEmpty() ? name : prefix + Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static void addSetters(final StringBuilder source, final Item item, final String self, final String prefix, final String result) {
        final var name = item.name();
        if (item.singularKind() == null) {
            source.append("public ").append(self).append(' ').append(setterName(prefix, name)).append('(').append(item.type())
                    .append(' ').append(name).append(") { this.").append(name).append(" = ").append(name).append("; ")
                    .append(item.hasDefault() ? "this." + name + "$set = true; " : "").append("return " + result + "; }\n");
            return;
        }
        final var one = item.singularName();
        final var clear = "clear" + Character.toUpperCase(name.charAt(0)) + name.substring(1);
        if ("map".equals(item.singularKind())) {
            final var key = item.typeArguments().get(0);
            final var value = item.typeArguments().get(1);
            if (one != null && !one.equals(name)) {
                source.append("public ").append(self).append(' ').append(setterName(prefix, one)).append('(').append(key).append(" key, ")
                        .append(value).append(" value) { if (this.").append(name).append("$key == null) { this.").append(name)
                        .append("$key = new java.util.ArrayList<").append(key).append(">(); this.").append(name)
                        .append("$value = new java.util.ArrayList<").append(value).append(">(); } this.").append(name)
                        .append("$key.add(key); this.").append(name).append("$value.add(value); return " + result + "; }\n");
            }
            source.append("public ").append(self).append(' ').append(setterName(prefix, name)).append("(java.util.Map<? extends ")
                    .append(key).append(", ? extends ").append(value).append("> map) { if (map == null) { throw new java.lang.NullPointerException(\"")
                    .append(name).append(" cannot be null\"); } if (this.").append(name).append("$key == null) { this.").append(name)
                    .append("$key = new java.util.ArrayList<").append(key).append(">(); this.").append(name)
                    .append("$value = new java.util.ArrayList<").append(value).append(">(); } for (java.util.Map.Entry<? extends ")
                    .append(key).append(", ? extends ").append(value).append("> entry : map.entrySet()) { this.").append(name)
                    .append("$key.add(entry.getKey()); this.").append(name).append("$value.add(entry.getValue()); } return " + result + "; }\n");
            source.append("public ").append(self).append(' ').append(clear).append("() { if (this.").append(name)
                    .append("$key != null) { this.").append(name).append("$key.clear(); this.").append(name).append("$value.clear(); } return " + result + "; }\n");
            return;
        }
        final var element = item.typeArguments().get(0);
        if (one != null && !one.equals(name)) {
            source.append("public ").append(self).append(' ').append(setterName(prefix, one)).append('(').append(element).append(" item) { if (this.")
                    .append(name).append(" == null) { this.").append(name).append(" = new java.util.ArrayList<").append(element)
                    .append(">(); } this.").append(name).append(".add(item); return " + result + "; }\n");
        }
        source.append("public ").append(self).append(' ').append(setterName(prefix, name)).append("(java.util.Collection<? extends ")
                .append(element).append("> items) { if (items == null) { throw new java.lang.NullPointerException(\"").append(name)
                .append(" cannot be null\"); } if (this.").append(name).append(" == null) { this.").append(name)
                .append(" = new java.util.ArrayList<").append(element).append(">(); } this.").append(name).append(".addAll(items); return " + result + "; }\n");
        source.append("public ").append(self).append(' ').append(clear).append("() { if (this.").append(name)
                .append(" != null) { this.").append(name).append(".clear(); } return " + result + "; }\n");
    }

    /** Adds the statements that make the value of the item to {@code source}, and returns the expression of it. */
    private static String buildValue(final StringBuilder source, final Item item, final String className, final String usedParameters, final String holder) {
        final var name = item.name();
        if (item.singularKind() == null) {
            if (item.hasDefault()) {
                return "" + holder + "." + name + "$set ? " + holder + "." + name + " : " + className + "." + (usedParameters.isEmpty() ? "" : usedParameters)
                        + "$default$" + name + "()";
            }
            return "" + holder + "." + name;
        }
        final var local = name + "$built";
        switch (item.singularKind()) {
            case "map" -> {
                final var key = item.typeArguments().get(0);
                final var value = item.typeArguments().get(1);
                source.append("java.util.Map<").append(key).append(", ").append(value).append("> ").append(local)
                        .append(" = new java.util.LinkedHashMap<").append(key).append(", ").append(value).append(">();\n")
                        .append("if (" + holder + ".").append(name).append("$key != null) { for (int i = 0; i < " + holder + ".").append(name)
                        .append("$key.size(); i++) { ").append(local).append(".put(" + holder + ".").append(name).append("$key.get(i), " + holder + ".")
                        .append(name).append("$value.get(i)); } }\n");
                return "java.util.Collections.unmodifiableMap(" + local + ")";
            }
            case "set" -> {
                final var element = item.typeArguments().get(0);
                source.append("java.util.Set<").append(element).append("> ").append(local).append(" = new java.util.LinkedHashSet<")
                        .append(element).append(">();\nif (" + holder + ".").append(name).append(" != null) { ").append(local)
                        .append(".addAll(" + holder + ".").append(name).append("); }\n");
                return "java.util.Collections.unmodifiableSet(" + local + ")";
            }
            default -> {
                final var element = item.typeArguments().get(0);
                source.append("java.util.List<").append(element).append("> ").append(local).append(" = new java.util.ArrayList<")
                        .append(element).append(">();\nif (" + holder + ".").append(name).append(" != null) { ").append(local)
                        .append(".addAll(" + holder + ".").append(name).append("); }\n");
                return "java.util.Collections.unmodifiableList(" + local + ")";
            }
        }
    }

    private static List<Tree> parse(final String members) {
        final CompilationUnit snippet;
        try {
            final var input = new ByteArrayInputStream(("class Snippet {\n" + members + "}").getBytes(StandardCharsets.UTF_8));
            snippet = (CompilationUnit) JavaCompilerParser.parse(input).accept(new JavaCompilerVisitor(null, false));
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
        return List.copyOf(snippet.getClasses().getFirst().getEnclosedElements());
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
