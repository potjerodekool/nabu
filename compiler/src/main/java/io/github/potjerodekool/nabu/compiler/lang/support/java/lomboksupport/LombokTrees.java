package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport;

import io.github.potjerodekool.nabu.compiler.lang.support.java.JavaCompilerParser;
import io.github.potjerodekool.nabu.compiler.lang.support.java.JavaCompilerVisitor;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.tree.CompilationUnit;
import io.github.potjerodekool.nabu.tree.Modifiers;
import io.github.potjerodekool.nabu.tree.Tree;
import io.github.potjerodekool.nabu.tree.TreeFilter;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;
import io.github.potjerodekool.nabu.tree.element.Function;
import io.github.potjerodekool.nabu.tree.element.Kind;
import io.github.potjerodekool.nabu.tree.element.impl.CClassDeclaration;
import io.github.potjerodekool.nabu.tree.expression.AnnotationTree;
import io.github.potjerodekool.nabu.tree.expression.ExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.PrimitiveTypeTree;
import io.github.potjerodekool.nabu.tree.statement.StatementTree;
import io.github.potjerodekool.nabu.tree.statement.VariableDeclaratorTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CBlockStatementTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CVariableDeclaratorTree;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The Lombok annotations that change the tree of the source file right after parsing, before the classes are entered
 * (so that the symbols are made from the changed tree): {@code @NonNull} on parameters, {@code @SneakyThrows},
 * {@code @UtilityClass}, the flags of {@code @Value} and {@code @FieldDefaults}. Statements are written as Java source
 * and parsed. Like {@link LombokBuilder} it only does something for a file that imports from lombok.
 */
public final class LombokTrees {

    private LombokTrees() {
    }

    public static void apply(final CompilationUnit unit,
                             final io.github.potjerodekool.nabu.tools.CompilerContext context,
                             final String fileName) {
        final var lombokImported = unit.getImportItems().stream()
                .anyMatch(item -> item.getQualified() != null && item.getQualified().toString().startsWith("lombok."));
        final var config = LombokConfig.forFile(fileName);
        final var pkg = unit.getPackageDeclaration() == null ? "" : unit.getPackageDeclaration().getIdentifier().toString() + ".";
        for (final var declaration : unit.getClasses()) {
            LombokConfig.register(context, pkg + declaration.getSimpleName(), config);
            visit(declaration, lombokImported, config);
            extractOn(declaration, context);
        }
    }

    /**
     * Takes {@code onMethod_}, {@code onConstructor_} and {@code onParam_} (also {@code onX = @__({...})}) out of the
     * annotations of the class and its fields; the handlers put them on the members they make.
     */
    private static void extractOn(final ClassDeclaration declaration,
                                  final io.github.potjerodekool.nabu.tools.CompilerContext context) {
        declaration.getModifiers().getAnnotations().forEach(annotation -> extractOn(annotation, context));
        for (final var member : declaration.getEnclosedElements()) {
            if (member instanceof ClassDeclaration nested) {
                extractOn(nested, context);
            } else if (member instanceof VariableDeclaratorTree field) {
                field.getAnnotations().forEach(annotation -> extractOn(annotation, context));
            }
        }
    }

    private static void extractOn(final AnnotationTree annotation,
                                  final io.github.potjerodekool.nabu.tools.CompilerContext context) {
        java.util.Map<String, List<AnnotationTree>> found = null;
        for (final var argument : List.copyOf(annotation.getArguments())) {
            if (argument instanceof io.github.potjerodekool.nabu.tree.expression.AssignmentExpressionTree assignment
                    && assignment.getLeft() instanceof io.github.potjerodekool.nabu.tree.expression.IdentifierTree name
                    && name.getName().matches("on(Method|Constructor|Param)_?")) {
                final var key = name.getName().replaceAll("_$", "");
                final var trees = new ArrayList<AnnotationTree>();
                collectAnnotations(assignment.getRight(), trees);
                if (found == null) {
                    found = new java.util.HashMap<>();
                }
                found.computeIfAbsent(key, k -> new ArrayList<>()).addAll(trees);
                annotation.getArguments().remove(argument);
            }
        }
        if (found != null) {
            LombokMembers.of(context).setOnAnnotations(annotation, found);
        }
    }

    /** The annotations in a value: one annotation, an array of them, and the {@code @__(...)} wrapper of Java 7. */
    private static void collectAnnotations(final Tree value,
                                           final List<AnnotationTree> into) {
        if (value instanceof AnnotationTree annotation) {
            if ("__".equals(annotation.getName().toString())) {
                annotation.getArguments().forEach(argument -> collectAnnotations(argument, into));
            } else {
                into.add(annotation);
            }
        } else if (value instanceof io.github.potjerodekool.nabu.tree.expression.NewArrayExpression array) {
            array.getElements().forEach(element -> collectAnnotations(element, into));
        }
    }


    static boolean has(final List<? extends AnnotationTree> annotations,
                       final String simpleName,
                       final boolean lombokImported) {
        return annotation(annotations, simpleName, lombokImported) != null;
    }

    static AnnotationTree annotation(final List<? extends AnnotationTree> annotations,
                                     final String simpleName,
                                     final boolean lombokImported) {
        for (final var annotation : annotations) {
            final var name = annotation.getName().toString();
            if (("lombok." + simpleName).equals(name) || ("lombok.experimental." + simpleName).equals(name) || (lombokImported && simpleName.equals(name))) {
                return annotation;
            }
        }
        return null;
    }

    private static void visit(final ClassDeclaration declaration,
                              final boolean lombokImported,
                              final LombokConfig config) {
        final var annotations = declaration.getModifiers().getAnnotations();

        if (has(annotations, "UtilityClass", lombokImported)) {
            utilityClass(declaration, lombokImported);
        }
        if (has(annotations, "Value", lombokImported) && !has(annotations, "NonFinal", lombokImported)) {
            declaration.getModifiers().addFlags(Flags.FINAL);
        }
        final boolean makeFinal = has(annotations, "Value", lombokImported);
        if (config.bool("lombok.fieldDefaults.defaultPrivate", false) || config.bool("lombok.fieldDefaults.defaultFinal", false)) {
            configuredFieldDefaults(declaration, config, lombokImported);
        }
        final var fieldDefaults = annotation(annotations, "FieldDefaults", lombokImported);
        if (makeFinal || fieldDefaults != null) {
            fieldDefaults(declaration, fieldDefaults, makeFinal, lombokImported);
        }

        if (has(annotations, "StandardException", lombokImported)) {
            standardException(declaration);
        }
        if (declaration instanceof CClassDeclaration target) {
            lazyGetters(target, lombokImported);
            withBy(target, lombokImported);
            final var fieldNames = annotation(annotations, "FieldNameConstants", lombokImported);
            if (fieldNames != null) {
                fieldNameConstants(target, fieldNames, lombokImported, config);
            }
        }

        for (final var member : List.copyOf(declaration.getEnclosedElements())) {
            if (member instanceof ClassDeclaration nested) {
                visit(nested, lombokImported, config);
            } else if (member instanceof Function function) {
                function(declaration, function, lombokImported, config);
            }
        }
    }

    /** {@code lombok.fieldDefaults.defaultPrivate} and {@code defaultFinal}: for all fields without an access modifier. */
    private static void configuredFieldDefaults(final ClassDeclaration declaration,
                                                final LombokConfig config,
                                                final boolean lombokImported) {
        for (final var member : declaration.getEnclosedElements()) {
            if (member instanceof CVariableDeclaratorTree field
                    && field.getKind() == Kind.FIELD
                    && !field.hasFlag(Flags.STATIC)
                    && !has(field.getModifiers().getAnnotations(), "NonFinal", lombokImported)) {
                if (config.bool("lombok.fieldDefaults.defaultPrivate", false) && !field.getModifiers().hasAccessModifier()) {
                    field.getModifiers().addFlags(Flags.PRIVATE);
                }
                if (config.bool("lombok.fieldDefaults.defaultFinal", false)) {
                    field.getModifiers().addFlags(Flags.FINAL);
                }
            }
        }
    }

    private static void utilityClass(final ClassDeclaration declaration,
                                     final boolean lombokImported) {
        declaration.getModifiers().addFlags(Flags.FINAL);
        for (final var member : declaration.getEnclosedElements()) {
            switch (member) {
                case Function function when function.getKind() == Kind.METHOD ->
                        function.getModifiers().addFlags(Flags.STATIC);
                case CVariableDeclaratorTree field when field.getKind() == Kind.FIELD ->
                        field.getModifiers().addFlags(Flags.STATIC);
                case ClassDeclaration nested -> nested.getModifiers().addFlags(Flags.STATIC);
                default -> {
                }
            }
        }
        if (TreeFilter.constructorsIn(declaration.getEnclosedElements()).isEmpty()
                && declaration instanceof CClassDeclaration target) {
            for (final var member : parse("private " + declaration.getSimpleName() + "() { throw new java.lang.UnsupportedOperationException("
                    + "\"This is a utility class and cannot be instantiated\"); }")) {
                target.enclosedElement(member);
            }
        }
    }

    /** {@code @Value} makes the fields private and final, {@code @FieldDefaults(level, makeFinal)} what it says. */
    private static void fieldDefaults(final ClassDeclaration declaration,
                                      final AnnotationTree fieldDefaults,
                                      final boolean value,
                                      final boolean lombokImported) {
        long add = 0;
        if (value) {
            add = Flags.PRIVATE | Flags.FINAL;
        }
        if (fieldDefaults != null) {
            final var text = fieldDefaults.getArguments().stream().map(LombokTrees::argumentText).collect(java.util.stream.Collectors.joining(", "));
            if (text.contains("PRIVATE")) {
                add |= Flags.PRIVATE;
            } else if (text.contains("PROTECTED")) {
                add |= Flags.PROTECTED;
            } else if (text.contains("PUBLIC")) {
                add |= Flags.PUBLIC;
            }
            if (text.contains("makeFinal") && text.contains("true")) {
                add |= Flags.FINAL;
            }
        }
        for (final var member : declaration.getEnclosedElements()) {
            if (member instanceof CVariableDeclaratorTree field
                    && field.getKind() == Kind.FIELD
                    && !field.hasFlag(Flags.STATIC)) {
                final var modifiers = field.getModifiers();
                if (has(modifiers.getAnnotations(), "NonFinal", lombokImported)) {
                    modifiers.addFlags(add & ~Flags.FINAL);
                } else {
                    modifiers.addFlags(modifiers.hasAccessModifier() ? add & Flags.FINAL : add);
                }
            }
        }
    }

    /** {@code lombok.nonNull.exceptionType}: NullPointerException (the default) or IllegalArgumentException. */
    public static String nonNullException(final LombokConfig config) {
        return "IllegalArgumentException".equals(config.get("lombok.nonNull.exceptionType"))
                ? "java.lang.IllegalArgumentException" : "java.lang.NullPointerException";
    }

    /** {@code @StandardException}: the four constructors of an exception. */
    /**
     * {@code @FieldNameConstants}: the nested class {@code Fields} with a constant for the name of every field
     * (with {@code asEnum = true} an enum, {@code innerTypeName} renames the class).
     */
    private static void fieldNameConstants(final CClassDeclaration target,
                                           final AnnotationTree annotation,
                                           final boolean lombokImported,
                                           final LombokConfig config) {
        final var text = annotation.getArguments().stream().map(LombokTrees::argumentText)
                .collect(java.util.stream.Collectors.joining(", ")).replace(" ", "");
        final boolean asEnum = text.contains("asEnum=true");
        final boolean onlyExplicit = text.contains("onlyExplicitlyIncluded=true")
                || config.bool("lombok.fieldNameConstants.onlyExplicitlyIncluded", false) && !text.contains("onlyExplicitlyIncluded=false");
        final var matcher = java.util.regex.Pattern.compile("innerTypeName=\"?(\\w+)").matcher(text);
        final var configuredName = config.get("lombok.fieldNameConstants.innerTypeName");
        final var innerName = matcher.find() ? matcher.group(1) : configuredName != null ? configuredName : "Fields";
        if (TreeFilter.classesIn(target.getEnclosedElements()).stream().anyMatch(nested -> innerName.equals(nested.getSimpleName()))) {
            return;
        }
        final var names = TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC) && !field.getName().getName().startsWith("$"))
                .filter(field -> !hasNested(field.getAnnotations(), "FieldNameConstants.Exclude"))
                .filter(field -> !onlyExplicit || hasNested(field.getAnnotations(), "FieldNameConstants.Include"))
                .map(field -> field.getName().getName())
                .toList();
        final var source = new StringBuilder();
        if (asEnum) {
            source.append("public enum ").append(innerName).append(" { ").append(String.join(", ", names)).append(" }");
        } else {
            source.append("public static final class ").append(innerName).append(" { private ").append(innerName).append("() { } ");
            for (final var name : names) {
                source.append("public static final java.lang.String ").append(constantName(name, config)).append(" = \"").append(name).append("\"; ");
            }
            source.append("}");
        }
        for (final var member : parse(source.toString())) {
            target.enclosedElement(member);
        }
    }

    /** The name of the constant of a field: {@code lombok.fieldNameConstants.uppercase} (camelCase to CAMEL_CASE), prefix and suffix. */
    private static String constantName(final String field, final LombokConfig config) {
        var name = field;
        if (config.bool("lombok.fieldNameConstants.uppercase", false)) {
            name = field.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(java.util.Locale.ROOT);
        }
        final var prefix = config.get("lombok.fieldNameConstants.prefix");
        final var suffix = config.get("lombok.fieldNameConstants.suffix");
        return (prefix != null ? prefix : "") + name + (suffix != null ? suffix : "");
    }

    /**
     * {@code @WithBy} (on the class or on a field): {@code withXBy(transformer)} returns a copy in which x is what the
     * transformer makes of it ({@code Function}, or {@code IntUnaryOperator}, {@code LongUnaryOperator} and
     * {@code DoubleUnaryOperator} for the primitive types). The class needs a constructor with all the fields.
     */
    private static void withBy(final CClassDeclaration target, final boolean lombokImported) {
        final boolean onClass = has(target.getModifiers().getAnnotations(), "WithBy", lombokImported);
        final var fields = TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC))
                .filter(field -> !(field.hasFlag(Flags.FINAL) && field.getValue() != null))
                .toList();
        final var parameters = target.getTypeParameters();
        final var typeParameters = LombokBuilder.typeParameters(parameters, false);
        final var self = target.getSimpleName() + typeParameters;
        for (final var field : fields) {
            if (!onClass && !has(field.getAnnotations(), "WithBy", lombokImported)) {
                continue;
            }
            final var name = field.getName().getName();
            final var type = LombokBuilder.text(field.getVariableType());
            final String operator;
            final String apply;
            switch (type) {
                case "int" -> { operator = "java.util.function.IntUnaryOperator"; apply = "applyAsInt"; }
                case "long" -> { operator = "java.util.function.LongUnaryOperator"; apply = "applyAsLong"; }
                case "double" -> { operator = "java.util.function.DoubleUnaryOperator"; apply = "applyAsDouble"; }
                default -> {
                    final var boxed = switch (type) {
                        case "boolean" -> "java.lang.Boolean";
                        case "char" -> "java.lang.Character";
                        case "byte" -> "java.lang.Byte";
                        case "short" -> "java.lang.Short";
                        case "float" -> "java.lang.Float";
                        default -> type;
                    };
                    operator = "java.util.function.Function<? super " + boxed + ", ? extends " + boxed + ">";
                    apply = "apply";
                }
            }
            final var arguments = fields.stream()
                    .map(other -> other == field ? transformed(type, apply, name) : "this." + other.getName().getName())
                    .collect(java.util.stream.Collectors.joining(", "));
            final var methodName = "with" + Character.toUpperCase(name.charAt(0)) + name.substring(1) + "By";
            if (TreeFilter.methodsIn(target.getEnclosedElements()).stream().anyMatch(method -> methodName.equals(method.getSimpleName()))) {
                continue;
            }
            for (final var member : parse("public " + self + " " + methodName + "(" + operator + " transformer) { return new "
                    + target.getSimpleName() + (parameters.isEmpty() ? "" : "<>") + "(" + arguments + "); }")) {
                target.enclosedElement(member);
            }
        }
    }

    /** The expression with the new value of the field; the result of a {@code Function} is unboxed by hand for the other primitives. */
    private static String transformed(final String type, final String apply, final String name) {
        final var call = "transformer." + apply + "(this." + name + ")";
        return switch (type) {
            case "boolean" -> "((java.lang.Boolean) " + call + ").booleanValue()";
            case "char" -> "((java.lang.Character) " + call + ").charValue()";
            case "byte" -> "((java.lang.Byte) " + call + ").byteValue()";
            case "short" -> "((java.lang.Short) " + call + ").shortValue()";
            case "float" -> "((java.lang.Float) " + call + ").floatValue()";
            case "int", "long", "double" -> call;
            // the cast: the result of a Function with a ? extends bound is not cast by the compiler itself
            default -> "((" + type + ") " + call + ")";
        };
    }

    private static boolean hasNested(final List<? extends AnnotationTree> annotations, final String name) {
        return annotations.stream().map(annotation -> annotation.getName().toString())
                .anyMatch(candidate -> candidate.equals(name) || candidate.equals("lombok." + name));
    }

    private static void standardException(final ClassDeclaration declaration) {
        if (!(declaration instanceof CClassDeclaration target)
                || !TreeFilter.constructorsIn(target.getEnclosedElements()).isEmpty()) {
            return;
        }
        final var name = declaration.getSimpleName();
        for (final var member : parse("public " + name + "() { super(); } "
                + "public " + name + "(java.lang.String message) { super(message); } "
                + "public " + name + "(java.lang.Throwable cause) { super(cause); } "
                + "public " + name + "(java.lang.String message, java.lang.Throwable cause) { super(message, cause); }")) {
            target.enclosedElement(member);
        }
    }

    /**
     * {@code @Getter(lazy = true)} on {@code private final T f = expr;}: the initializer moves to a method, and the getter
     * computes it on the first call (double-checked, under a lock).
     */
    private static void lazyGetters(final CClassDeclaration target,
                                    final boolean lombokImported) {
        for (final var field : List.copyOf(TreeFilter.fieldsIn(target.getEnclosedElements()))) {
            final var getter = annotation(field.getAnnotations(), "Getter", lombokImported);
            if (getter == null || field.getValue() == null || field.hasFlag(Flags.STATIC)
                    || !getter.getArguments().stream().map(LombokTrees::argumentText)
                    .anyMatch(text -> text.replace(" ", "").equals("lazy=true"))
                    || !(field instanceof CVariableDeclaratorTree declarator)) {
                continue;
            }
            final var name = field.getName().getName();
            final var type = LombokBuilder.text(field.getVariableType());
            final var getterName = (type.equals("boolean") ? "is" : "get") + Character.toUpperCase(name.charAt(0)) + name.substring(1);
            final var members = parse("private volatile boolean " + name + "$init; "
                    + "private final java.lang.Object " + name + "$lock = new java.lang.Object(); "
                    + "private " + type + " " + name + "$compute() { return null; } "
                    + "public " + type + " " + getterName + "() { "
                    + "if (!this." + name + "$init) { synchronized (this." + name + "$lock) { "
                    + "if (!this." + name + "$init) { this." + name + " = this." + name + "$compute(); this." + name + "$init = true; } } } "
                    + "return this." + name + "; }");
            for (final var member : members) {
                target.enclosedElement(member);
                if (member instanceof Function function && function.getSimpleName().equals(name + "$compute")
                        && field.getValue() instanceof ExpressionTree value) {
                    final var body = (CBlockStatementTree) function.getBody();
                    body.getStatements().clear();
                    body.getStatements().add(new io.github.potjerodekool.nabu.tree.statement.impl.CReturnStatementTree(value));
                }
            }
            declarator.setValue(null);
            declarator.getModifiers().clearFlags(Flags.FINAL);
        }
    }

    /** The null checks of {@code @NonNull} parameters, and {@code @SneakyThrows}. */
    private static void function(final ClassDeclaration declaration,
                                 final Function function,
                                 final boolean lombokImported,
                                 final LombokConfig config) {
        if (function.getBody() == null || !(function.getBody() instanceof CBlockStatementTree body)) {
            return;
        }

        final var checks = new ArrayList<StatementTree>();
        for (final var parameter : function.getParameters()) {
            if (has(parameter.getAnnotations(), "NonNull", lombokImported)
                    && !(parameter.getVariableType() instanceof PrimitiveTypeTree)) {
                final var name = parameter.getName().getName();
                checks.addAll(statements("if (" + name + " == null) { throw new " + nonNullException(config) + "(\""
                        + name + " is marked non-null but is null\"); }"));
            }
        }
        if (!checks.isEmpty()) {
            // after this(...) or super(...)
            int index = 0;
            if (!body.getStatements().isEmpty()
                    && body.getStatements().getFirst().toString().matches("(?s)\\s*(this|super)\\s*\\(.*")) {
                index = 1;
            }
            body.getStatements().addAll(index, checks);
        }

        locals(body, lombokImported);

        final var sneaky = annotation(function.getModifiers().getAnnotations(), "SneakyThrows", lombokImported);
        if (sneaky != null && declaration instanceof CClassDeclaration target) {
            sneakyThrows(target, body, sneaky);
        }

        if (declaration instanceof CClassDeclaration target) {
            lockedBody(target, function, body, lombokImported);
        }

        if (has(function.getModifiers().getAnnotations(), "Synchronized", lombokImported)
                && declaration instanceof CClassDeclaration target) {
            synchronizedBody(target, function, body);
        }
    }

    private static void synchronizedBody(final CClassDeclaration target,
                                         final Function function,
                                         final CBlockStatementTree body) {
        final boolean isStatic = function.hasFlag(Flags.STATIC);
        final var lock = isStatic ? "$LOCK" : "$lock";
        final boolean exists = TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .anyMatch(field -> lock.equals(field.getName().getName()));
        if (!exists) {
            for (final var member : parse("private " + (isStatic ? "static " : "") + "final java.lang.Object[] " + lock
                    + " = new java.lang.Object[0];")) {
                target.enclosedElement(member);
            }
        }
        final var original = new ArrayList<>(body.getStatements());
        final var wrapper = (io.github.potjerodekool.nabu.tree.statement.SynchronizedStatement) statements("synchronized (" + lock + ") { }").getFirst();
        ((CBlockStatementTree) wrapper.getBody()).statement(original);
        body.getStatements().clear();
        body.getStatements().add(wrapper);
    }

    /**
     * Local variables in a block: {@code @Cleanup x = ...;} closes {@code x} after the rest of the block (try/finally),
     * and {@code val x = ...} of Lombok becomes {@code final var} (also in the header of a for loop). The bodies of
     * if, for, while, try and synchronized statements are looked at too.
     */
    private static void locals(final CBlockStatementTree block,
                               final boolean lombokImported) {
        final var statements = block.getStatements();
        for (int i = 0; i < statements.size(); i++) {
            final var statement = statements.get(i);
            walk(statement, lombokImported);
            if (statement instanceof ClassDeclaration helper
                    && has(helper.getModifiers().getAnnotations(), "Helper", lombokImported)) {
                helper(statements, i, helper);
                continue;
            }
            if (!(statement instanceof CVariableDeclaratorTree local) || local.getKind() == Kind.FIELD) {
                continue;
            }
            lombokVal(local, lombokImported);
            final var cleanup = annotation(local.getAnnotations(), "Cleanup", lombokImported);
            if (cleanup != null) {
                final var method = cleanup.getArguments().stream().map(LombokTrees::argumentText)
                        .map(text -> text.replaceAll("^value\\s*=\\s*", "")).findFirst().orElse("close");
                final var name = local.getName().getName();
                final var rest = new ArrayList<>(statements.subList(i + 1, statements.size()));
                final var wrapper = (io.github.potjerodekool.nabu.tree.statement.impl.CTryStatementTree) statements(
                        "try { } finally { if (" + name + " != null) { " + name + "." + method + "(); } }").getFirst();
                ((CBlockStatementTree) wrapper.getBody()).statement(rest);
                locals((CBlockStatementTree) wrapper.getBody(), lombokImported);
                while (statements.size() > i + 1) {
                    statements.remove(statements.size() - 1);
                }
                statements.add(wrapper);
                return;
            }
        }
    }

    /**
     * {@code @Helper} on a local class: its methods can be called without a receiver in the rest of the block. The
     * class gets an instance after its declaration, and the calls get that instance as receiver.
     */
    private static void helper(final List<StatementTree> statements,
                               final int index,
                               final ClassDeclaration helper) {
        final var name = helper.getSimpleName();
        final var instance = "$" + name;
        final var methods = new java.util.HashSet<String>();
        TreeFilter.methodsIn(helper.getEnclosedElements()).forEach(method -> methods.add(method.getSimpleName()));
        statements.addAll(index + 1, statements("final " + name + " " + instance + " = new " + name + "();"));

        final var translator = new io.github.potjerodekool.nabu.compiler.backend.lower.AbstractTreeTranslator<Void>() {
            @Override
            public Tree visitMethodInvocation(final io.github.potjerodekool.nabu.tree.expression.MethodInvocationTree invocation,
                                              final Void param) {
                final var translated = (io.github.potjerodekool.nabu.tree.expression.MethodInvocationTree) super.visitMethodInvocation(invocation, param);
                if (invocation.getMethodSelector() instanceof io.github.potjerodekool.nabu.tree.expression.IdentifierTree selector
                        && methods.contains(selector.getName())) {
                    return translated.builder()
                            .methodSelector(new io.github.potjerodekool.nabu.tree.expression.impl.CFieldAccessExpressionTree(
                                    new io.github.potjerodekool.nabu.tree.expression.impl.CIdentifierTree(instance),
                                    new io.github.potjerodekool.nabu.tree.expression.impl.CIdentifierTree(selector.getName())))
                            .build();
                }
                return translated;
            }

            // the translator does not go into these
            @Override
            public Tree visitBinaryExpression(final io.github.potjerodekool.nabu.tree.expression.BinaryExpressionTree binary,
                                              final Void param) {
                final var left = (ExpressionTree) acceptTree(binary.getLeft(), param);
                final var right = (ExpressionTree) acceptTree(binary.getRight(), param);
                return left == binary.getLeft() && right == binary.getRight()
                        ? binary : binary.builder().left(left).right(right).build();
            }

            @Override
            public Tree visitParenthesizedExpression(final io.github.potjerodekool.nabu.tree.expression.ParenthesizedExpression parenthesized,
                                                     final Void param) {
                final var inner = (ExpressionTree) acceptTree(parenthesized.getExpression(), param);
                return inner == parenthesized.getExpression() ? parenthesized
                        : new io.github.potjerodekool.nabu.tree.expression.impl.CParenthesizedExpressionTree(inner,
                        parenthesized.getLineNumber(), parenthesized.getColumnNumber());
            }

            @Override
            public Tree visitCastExpression(final io.github.potjerodekool.nabu.tree.expression.CastExpressionTree cast,
                                            final Void param) {
                final var inner = (ExpressionTree) acceptTree(cast.getExpression(), param);
                return inner == cast.getExpression() ? cast : new io.github.potjerodekool.nabu.tree.expression.impl.CCastExpressionTree(
                        cast.getTargetType(), inner, cast.getLineNumber(), cast.getColumnNumber());
            }
        };
        for (int i = index + 2; i < statements.size(); i++) {
            final var original = statements.get(i);
            final var translated = translator.acceptTree(original, null);
            // a kind of tree that the translator does not know gives null: the statement stays as it is
            if (translated instanceof StatementTree statement) {
                statements.set(i, statement);
            }
        }
    }

    /** {@code val} (and, as it is the same for the parser, {@code var}) becomes {@code final var}. */
    private static void lombokVal(final VariableDeclaratorTree local,
                                  final boolean lombokImported) {
        if (lombokImported
                && local instanceof CVariableDeclaratorTree declarator
                && declarator.getVariableType() instanceof io.github.potjerodekool.nabu.tree.expression.IdentifierTree type
                && "val".equals(type.getName())) {
            declarator.setVariableType(((VariableDeclaratorTree) ((Function) parse("void s$() { var v = 1; }").getFirst())
                    .getBody().getStatements().getFirst()).getVariableType());
            declarator.getModifiers().addFlags(Flags.FINAL);
        }
    }

    private static void walk(final StatementTree statement,
                             final boolean lombokImported) {
        if (statement == null) {
            return;
        }
        switch (statement) {
            case CBlockStatementTree block -> locals(block, lombokImported);
            case io.github.potjerodekool.nabu.tree.statement.IfStatementTree ifStatement -> {
                walk(ifStatement.getThenStatement(), lombokImported);
                if (ifStatement.getElseStatement() != null) {
                    walk(ifStatement.getElseStatement(), lombokImported);
                }
            }
            case io.github.potjerodekool.nabu.tree.statement.ForStatementTree forStatement -> {
                java.util.Optional.ofNullable(forStatement.getForInit()).orElse(List.of()).forEach(init -> {
                    if (init instanceof VariableDeclaratorTree local) {
                        lombokVal(local, lombokImported);
                    }
                });
                walk(forStatement.getStatement(), lombokImported);
            }
            case io.github.potjerodekool.nabu.tree.statement.EnhancedForStatementTree forEach -> {
                lombokVal(forEach.getLocalVariable(), lombokImported);
                walk(forEach.getStatement(), lombokImported);
            }
            case io.github.potjerodekool.nabu.tree.statement.WhileStatementTree whileStatement -> walk(whileStatement.getBody(), lombokImported);
            case io.github.potjerodekool.nabu.tree.statement.DoWhileStatementTree doWhile -> walk(doWhile.getBody(), lombokImported);
            case io.github.potjerodekool.nabu.tree.statement.TryStatementTree tryStatement -> {
                walk(tryStatement.getBody(), lombokImported);
                tryStatement.getCatchers().forEach(catcher -> walk(catcher.getBody(), lombokImported));
                if (tryStatement.getFinalizer() != null) {
                    walk(tryStatement.getFinalizer(), lombokImported);
                }
            }
            case io.github.potjerodekool.nabu.tree.statement.SynchronizedStatement sync -> walk(sync.getBody(), lombokImported);
            default -> {
            }
        }
    }

    /** {@code @Locked}, {@code @Locked.Read} and {@code @Locked.Write}: the method runs with a lock held. */
    private static void lockedBody(final CClassDeclaration target,
                                   final Function function,
                                   final CBlockStatementTree body,
                                   final boolean lombokImported) {
        final var annotations = function.getModifiers().getAnnotations();
        String kind = null;
        AnnotationTree annotation = null;
        for (final var candidate : new String[]{"Locked", "Locked.Read", "Locked.Write"}) {
            final var found = annotation(annotations, candidate, lombokImported);
            if (found != null) {
                kind = candidate;
                annotation = found;
            }
        }
        if (annotation == null) {
            return;
        }
        final boolean shared = !"Locked".equals(kind);
        final boolean isStatic = function.hasFlag(Flags.STATIC);
        final var named = annotation.getArguments().stream().map(LombokTrees::argumentText)
                .map(text -> text.replaceAll("^value\\s*=\\s*", "")).filter(text -> !text.isBlank()).findFirst().orElse(null);
        final var field = named != null ? named : (isStatic ? "$LOCK" : "$lock");
        if (named == null && TreeFilter.fieldsIn(target.getEnclosedElements()).stream()
                .noneMatch(f -> field.equals(f.getName().getName()))) {
            final var implementation = shared ? "java.util.concurrent.locks.ReentrantReadWriteLock" : "java.util.concurrent.locks.ReentrantLock";
            // the interface as the type: readLock() then returns Lock, not the nested class ReentrantReadWriteLock.ReadLock
            final var type = shared ? "java.util.concurrent.locks.ReadWriteLock" : "java.util.concurrent.locks.Lock";
            for (final var member : parse("private " + (isStatic ? "static " : "") + "final " + type + " " + field + " = new " + implementation + "();")) {
                target.enclosedElement(member);
            }
        }
        // a local variable for the lock of a read/write lock: a call on the result of a call is not resolved here
        final var held = shared ? "lock$held" : field;
        final var prefix = shared
                ? "java.util.concurrent.locks.Lock lock$held = " + field + ("Locked.Read".equals(kind) ? ".readLock(); " : ".writeLock(); ")
                : "";
        final var original = new ArrayList<>(body.getStatements());
        final var wrapper = statements(prefix + held + ".lock(); try { } finally { " + held + ".unlock(); }");
        ((CBlockStatementTree) ((io.github.potjerodekool.nabu.tree.statement.impl.CTryStatementTree) wrapper.getLast()).getBody()).statement(original);
        body.getStatements().clear();
        body.getStatements().addAll(wrapper);
    }

    private static void sneakyThrows(final CClassDeclaration target,
                                     final CBlockStatementTree body,
                                     final AnnotationTree annotation) {
        final var caught = new ArrayList<String>();
        for (final var argument : annotation.getArguments()) {
            collectClassLiterals(argument, caught);
        }
        if (caught.isEmpty()) {
            caught.add("java.lang.Throwable");
        }

        final var helper = "lombok$sneakyThrow";
        if (TreeFilter.methodsIn(target.getEnclosedElements()).stream().noneMatch(m -> helper.equals(m.getSimpleName()))) {
            for (final var member : parse("private static <T extends java.lang.Throwable> java.lang.RuntimeException " + helper
                    + "(java.lang.Throwable t) throws T { throw (T) t; }")) {
                target.enclosedElement(member);
            }
        }

        final var original = new ArrayList<>(body.getStatements());
        final var wrapper = statements("try { } catch (" + String.join(" | ", caught) + " t$) { throw "
                + target.getSimpleName() + ".<java.lang.RuntimeException>" + helper + "(t$); }");
        final var tryStatement = (io.github.potjerodekool.nabu.tree.statement.impl.CTryStatementTree) wrapper.getFirst();
        ((CBlockStatementTree) tryStatement.getBody()).statement(original);
        body.getStatements().clear();
        body.getStatements().add(tryStatement);
    }

    /** The source text of an annotation argument: {@code name = value}, a name, a literal. */
    static String argumentText(final Tree argument) {
        return switch (argument) {
            case io.github.potjerodekool.nabu.tree.expression.AssignmentExpressionTree assignment ->
                    argumentText(assignment.getLeft()) + " = " + argumentText(assignment.getRight());
            case io.github.potjerodekool.nabu.tree.expression.LiteralExpressionTree literal -> String.valueOf(literal.getLiteral());
            default -> LombokBuilder.text(argument);
        };
    }

    private static void collectClassLiterals(final Tree argument,
                                             final List<String> into) {
        final var text = argumentText(argument);
        for (final var match : java.util.regex.Pattern.compile("([\\w.]+)\\.class").matcher(text).results().toList()) {
            into.add(match.group(1));
        }
    }

    private static List<StatementTree> statements(final String source) {
        final var methods = parse("void snippet$() { " + source + " }");
        final var function = (Function) methods.getFirst();
        return new ArrayList<>(function.getBody().getStatements());
    }

    private static List<Tree> parse(final String members) {
        try {
            final var input = new ByteArrayInputStream(("class Snippet { " + members + " }").getBytes(StandardCharsets.UTF_8));
            final var unit = (CompilationUnit) JavaCompilerParser.parse(input).accept(new JavaCompilerVisitor(null, false));
            return List.copyOf(unit.getClasses().getFirst().getEnclosedElements());
        } catch (final IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
