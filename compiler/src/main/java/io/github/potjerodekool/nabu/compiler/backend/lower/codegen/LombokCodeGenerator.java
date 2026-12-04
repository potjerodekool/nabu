package io.github.potjerodekool.nabu.compiler.backend.lower.codegen;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.frontend.desugar.lambda.TypeExpressionCreator;
import io.github.potjerodekool.nabu.compiler.impl.CompilerContextImpl;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokMembers;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler.LombokAccessUtils;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ExecutableElement;
import io.github.potjerodekool.nabu.lang.model.element.VariableElement;
import io.github.potjerodekool.nabu.tools.Constants;
import io.github.potjerodekool.nabu.tree.Modifiers;
import io.github.potjerodekool.nabu.tree.Tag;
import io.github.potjerodekool.nabu.tree.TreeFilter;
import io.github.potjerodekool.nabu.tree.TreeMaker;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;
import io.github.potjerodekool.nabu.tree.element.Function;
import io.github.potjerodekool.nabu.tree.element.Kind;
import io.github.potjerodekool.nabu.tree.element.impl.CClassDeclaration;
import io.github.potjerodekool.nabu.tree.element.impl.CFunction;
import io.github.potjerodekool.nabu.tree.expression.ExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.IdentifierTree;
import io.github.potjerodekool.nabu.tree.expression.LiteralExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.PrimitiveTypeTree;
import io.github.potjerodekool.nabu.tree.expression.impl.CBinaryExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.impl.CFieldAccessExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.impl.CIdentifierTree;
import io.github.potjerodekool.nabu.tree.statement.StatementTree;
import io.github.potjerodekool.nabu.tree.statement.ThrowStatement;
import io.github.potjerodekool.nabu.tree.statement.VariableDeclaratorTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CBlockStatementTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CExpressionStatementTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CReturnStatementTree;
import io.github.potjerodekool.nabu.tree.statement.impl.CVariableDeclaratorTree;
import io.github.potjerodekool.nabu.type.ExecutableType;
import io.github.potjerodekool.nabu.type.TypeKind;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Gives the members that the Lombok handlers added to a class as symbols (getters, setters, constructors; see
 * {@link LombokMembers}) their function trees with a body, so that the class file has them: {@code return this.f;},
 * {@code this.f = p;}, and {@code super(); this.f = p; ...}.
 */
public class LombokCodeGenerator {

    private final CompilerContextImpl compilerContext;

    public LombokCodeGenerator(final CompilerContextImpl compilerContext) {
        this.compilerContext = compilerContext;
    }

    public void generateCode(final ClassDeclaration classDeclaration) {
        if (!(classDeclaration instanceof CClassDeclaration declaration)
                || !(declaration.getClassSymbol() instanceof ClassSymbol clazz)) {
            return;
        }

        final var registry = LombokMembers.of(compilerContext);

        final var withTree = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        declaration.getEnclosedElements().stream()
                .filter(Function.class::isInstance)
                .map(Function.class::cast)
                .filter(function -> function.getMethodSymbol() != null)
                .forEach(function -> withTree.add(function.getMethodSymbol()));

        final var generated = new ArrayList<Function>();
        final var methods = new ArrayList<ExecutableElement>();
        methods.addAll(ElementFilter.constructorsIn(clazz.getEnclosedElements()));
        methods.addAll(ElementFilter.methodsIn(clazz.getEnclosedElements()));

        for (final var method : methods) {
            final var member = registry.find(method);
            if (member != null && !withTree.contains(method)) {
                generated.add(createFunction(method, member, clazz, declaration));
            }
        }

        generated.forEach(declaration::enclosedElement);

        final var implicit = registry.implicitConstructor(clazz);
        if (implicit != null) {
            declaration.enclosedElements(declaration.getEnclosedElements().stream()
                    .filter(element -> element != implicit
                            && !(element instanceof Function function && function.getMethodSymbol() == implicit.getMethodSymbol()))
                    .toList());
        }
    }

    private Function createFunction(final ExecutableElement method,
                                    final LombokMembers.Member member,
                                    final ClassSymbol clazz,
                                    final CClassDeclaration declaration) {
        final var parameters = new ArrayList<VariableDeclaratorTree>();
        for (final var parameter : method.getParameters()) {
            final var name = new CIdentifierTree(parameter.getSimpleName());
            name.setSymbol(parameter);
            parameters.add(new CVariableDeclaratorTree(
                    Kind.PARAMETER,
                    new Modifiers(0L),
                    parameter.asType().accept(new TypeExpressionCreator(), null),
                    name,
                    null,
                    null
            ));
        }

        final var statements = new ArrayList<StatementTree>();
        final ExpressionTree returnType;
        final Kind kind;

        switch (member.kind()) {
            case GETTER -> {
                kind = Kind.METHOD;
                returnType = method.getReturnType().accept(new TypeExpressionCreator(), null);
                statements.add(new CReturnStatementTree(fieldAccess(clazz, member.fields().getFirst())));
            }
            case SETTER -> {
                kind = Kind.METHOD;
                returnType = method.getReturnType().accept(new TypeExpressionCreator(), null);
                statements.addAll(nullCheck(clazz, member.fields().getFirst(), method.getParameters().getFirst()));
                statements.add(assign(clazz, member.fields().getFirst(), method.getParameters().getFirst()));
                // @Accessors(chain = true): the setter returns the object itself
                statements.add(method.getReturnType().getKind() == TypeKind.VOID
                        ? new CReturnStatementTree(null, -1, -1)
                        : new CReturnStatementTree(thisExpression(clazz)));
            }
            case CONSTRUCTOR, FORCED_CONSTRUCTOR -> {
                kind = Kind.CONSTRUCTOR;
                final var voidTree = TreeMaker.primitiveTypeTree(PrimitiveTypeTree.Kind.VOID, -1, -1);
                voidTree.setType(compilerContext.getTypes().getNoType(TypeKind.VOID));
                returnType = voidTree;
                final var implicit = LombokMembers.of(compilerContext).implicitConstructor(clazz);
                if (implicit != null && implicit.getBody() != null) {
                    // super(); and the initializers, as the compiler made and resolved them
                    statements.addAll(implicit.getBody().getStatements().stream()
                            .filter(statement -> !(statement instanceof CReturnStatementTree))
                            .toList());
                } else {
                    statements.add(superCall(clazz));
                    statements.addAll(fieldInitializers(clazz, declaration));
                }
                if (member.kind() == LombokMembers.Kind.FORCED_CONSTRUCTOR) {
                    for (final var field : member.fields()) {
                        statements.add(assignDefault(clazz, field));
                    }
                } else {
                    for (int i = 0; i < member.fields().size(); i++) {
                        statements.addAll(nullCheck(clazz, member.fields().get(i), method.getParameters().get(i)));
                    }
                    for (int i = 0; i < member.fields().size(); i++) {
                        statements.add(assign(clazz, member.fields().get(i), method.getParameters().get(i)));
                    }
                }
                statements.add(new CReturnStatementTree(null, -1, -1));
            }
            case DELEGATE -> {
                kind = Kind.METHOD;
                returnType = method.getReturnType().accept(new TypeExpressionCreator(), null);
                final var original = LombokMembers.of(compilerContext).delegateTarget(method);
                final var arguments = new ArrayList<ExpressionTree>();
                for (final var parameter : method.getParameters()) {
                    final var value = new CIdentifierTree(parameter.getSimpleName());
                    value.setSymbol(parameter);
                    value.setType(parameter.asType());
                    arguments.add(value);
                }
                final var selector = new CFieldAccessExpressionTree(
                        fieldAccess(clazz, member.fields().getFirst()),
                        new CIdentifierTree(original.getSimpleName()));
                selector.setType(member.fields().getFirst().asType());
                final var invocation = TreeMaker.methodInvocationTree(selector, List.of(), arguments, -1, -1);
                invocation.setMethodType((ExecutableType) original.asType());
                if (method.getReturnType().getKind() == TypeKind.VOID) {
                    statements.add(new CExpressionStatementTree(invocation));
                    statements.add(new CReturnStatementTree(null, -1, -1));
                } else if (method.getReturnType().getKind().isPrimitive()
                        || compilerContext.getTypes().isSameType(compilerContext.getTypes().erasure(original.getReturnType()),
                        compilerContext.getTypes().erasure(method.getReturnType()))) {
                    statements.add(new CReturnStatementTree(invocation));
                } else {
                    // the delegate method returns a type variable: a cast to the type of this method
                    final var target = method.getReturnType().accept(new TypeExpressionCreator(), null);
                    final var cast = new io.github.potjerodekool.nabu.tree.expression.impl.CCastExpressionTree(target, invocation);
                    cast.setType(method.getReturnType());
                    statements.add(new CReturnStatementTree(cast));
                }
            }
            case STATIC_FACTORY -> {
                kind = Kind.METHOD;
                returnType = method.getReturnType().accept(new TypeExpressionCreator(), null);
                final var arguments = new ArrayList<ExpressionTree>();
                for (final var parameter : method.getParameters()) {
                    final var value = new CIdentifierTree(parameter.getSimpleName());
                    value.setSymbol(parameter);
                    value.setType(parameter.asType());
                    arguments.add(value);
                }
                statements.add(new CReturnStatementTree(construct(clazz, arguments)));
            }
            case WITH -> {
                kind = Kind.METHOD;
                returnType = method.getReturnType().accept(new TypeExpressionCreator(), null);
                statements.addAll(nullCheck(clazz, member.fields().getFirst(), method.getParameters().getFirst()));
                statements.add(new CReturnStatementTree(copy(clazz, member.fields().getFirst(), method.getParameters().getFirst())));
            }
            default -> throw new IllegalStateException(String.valueOf(member.kind()));
        }

        final var function = new CFunction(
                method.getSimpleName(),
                kind,
                new Modifiers(method.getFlags()),
                List.of(),
                null,
                parameters,
                returnType,
                List.of(),
                new CBlockStatementTree(statements),
                null,
                -1,
                -1
        );
        function.setMethodSymbol(method);
        return function;
    }

    /**
     * {@code this.f = <initializer>;} for the fields that have one that is not a literal: TypeEnter put these in the
     * constructors that the class had then (a literal is set by the IR generation).
     */
    private List<StatementTree> fieldInitializers(final ClassSymbol clazz,
                                                  final CClassDeclaration declaration) {
        final var statements = new ArrayList<StatementTree>();
        final boolean hasInitializers = !TreeFilter.instanceInitializersIn(declaration.getEnclosedElements()).isEmpty();
        // JLS 12.5: the field initializers and the instance initializers run in the order of the source
        for (final var element : declaration.getEnclosedElements()) {
            if (element instanceof Function initializer
                    && initializer.getKind() == Kind.INSTANCE_INIT
                    && initializer.getBody() != null) {
                statements.addAll(initializer.getBody().getStatements());
            } else if (element instanceof io.github.potjerodekool.nabu.tree.statement.VariableDeclaratorTree field
                    && field.getKind() == Kind.FIELD
                    && !field.hasFlag(Flags.STATIC)
                    && field.getValue() instanceof ExpressionTree value) {
                // a literal is set by the IR generation, except that a block may read the field before its declaration
                if (value instanceof LiteralExpressionTree
                        && (!hasInitializers || field.hasFlag(Flags.FINAL))) {
                    continue;
                }
                if (field.getName().getSymbol() instanceof VariableElement variable) {
                    statements.add(new CExpressionStatementTree(new CBinaryExpressionTree(
                            fieldAccess(clazz, variable),
                            Tag.ASSIGN,
                            value
                    )));
                }
            }
        }
        return statements;
    }

    /**
     * {@code if (p == null) throw new NullPointerException("p is marked non-null but is null");} for a field with
     * {@code @NonNull}, as Lombok puts in the setter and the constructor.
     */
    private List<StatementTree> nullCheck(final ClassSymbol clazz,
                                          final VariableElement field,
                                          final VariableElement parameter) {
        final boolean nonNull = field.getAnnotationMirrors().stream()
                .anyMatch(annotation -> annotation.getAnnotationType().asTypeElement() != null
                        && "lombok.NonNull".equals(annotation.getAnnotationType().asTypeElement().getQualifiedName()));
        if (!nonNull || field.asType().getKind().isPrimitive()) {
            return List.of();
        }

        final var module = clazz.getModuleElement();
        final var loader = compilerContext.getClassElementLoader();
        final var booleanType = compilerContext.getTypes().getPrimitiveType(TypeKind.BOOLEAN);

        final var value = new CIdentifierTree(parameter.getSimpleName());
        value.setSymbol(parameter);
        value.setType(parameter.asType());
        final var nullLiteral = TreeMaker.literalExpressionTree(null, -1, -1);
        nullLiteral.setType(compilerContext.getTypes().getNullType());
        final var isNull = TreeMaker.binaryExpressionTree(value, Tag.EQ, nullLiteral, -1, -1);
        isNull.setType(booleanType);

        final var message = TreeMaker.literalExpressionTree(
                field.getSimpleName() + " is marked non-null but is null", -1, -1);
        message.setType(loader.loadClass(module, Constants.STRING).asType());
        final var exceptionType = loader.loadClass(module, io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokTrees.nonNullException(
                io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokConfig.of(compilerContext, clazz))).asType();
        final var name = exceptionType.accept(new TypeExpressionCreator(), null);
        name.setType(exceptionType);
        final var creation = TreeMaker.newClassExpression(name, List.of(), List.of(message), null, -1, -1);
        creation.setType(exceptionType);

        return List.of(TreeMaker.ifStatementTree(isNull, ThrowStatement.create(creation, -1, -1), null, -1, -1));
    }

    /** {@code new C(this.a, ..., parameter, ...)}: the constructor of all fields, the one field replaced. */
    private ExpressionTree copy(final ClassSymbol clazz,
                                final VariableElement replaced,
                                final VariableElement parameter) {
        final var fields = LombokAccessUtils.instanceFields(clazz, false, compilerContext);
        final var arguments = new ArrayList<ExpressionTree>();
        for (final var field : fields) {
            if (field.getSimpleName().equals(replaced.getSimpleName())) {
                final var value = new CIdentifierTree(parameter.getSimpleName());
                value.setSymbol(parameter);
                value.setType(parameter.asType());
                arguments.add(value);
            } else {
                arguments.add(fieldAccess(clazz, field));
            }
        }
        final var hasConstructor = ElementFilter.constructorsIn(clazz.getEnclosedElements()).stream()
                .anyMatch(constructor -> constructor.getParameters().size() == fields.size());
        if (!hasConstructor) {
            throw new IllegalStateException("Lombok: @With on " + clazz.getQualifiedName()
                    + " needs a constructor of all " + fields.size() + " fields");
        }
        return construct(clazz, arguments);
    }

    private static ExpressionTree construct(final ClassSymbol clazz,
                                            final List<ExpressionTree> arguments) {
        final var name = clazz.asType().accept(new TypeExpressionCreator(), null);
        name.setType(clazz.asType());
        final var creation = TreeMaker.newClassExpression(name, List.of(), arguments, null, -1, -1);
        creation.setType(clazz.asType());
        return creation;
    }

    /** {@code this.f = 0;}, {@code false} or {@code null}: the value of a field that {@code force = true} sets. */
    private StatementTree assignDefault(final ClassSymbol clazz,
                                        final VariableElement field) {
        final Object value = switch (field.asType().getKind()) {
            case BOOLEAN -> Boolean.FALSE;
            case LONG -> 0L;
            case FLOAT -> 0f;
            case DOUBLE -> 0d;
            case CHAR -> ' ';
            case BYTE, SHORT, INT -> 0;
            default -> null;
        };
        final var literal = TreeMaker.literalExpressionTree(value, -1, -1);
        literal.setType(value == null ? compilerContext.getTypes().getNullType() : field.asType());
        return new CExpressionStatementTree(new CBinaryExpressionTree(fieldAccess(clazz, field), Tag.ASSIGN, literal));
    }

    private static IdentifierTree thisExpression(final ClassSymbol clazz) {
        final var thisExpression = new CIdentifierTree(Constants.THIS);
        thisExpression.setSymbol(clazz);
        return thisExpression;
    }

    private static CFieldAccessExpressionTree fieldAccess(final ClassSymbol clazz,
                                                          final VariableElement field) {
        final var identifier = new CIdentifierTree(field.getSimpleName());
        identifier.setSymbol(field);
        final var access = new CFieldAccessExpressionTree(thisExpression(clazz), identifier);
        access.setType(field.asType());
        return access;
    }

    private static StatementTree assign(final ClassSymbol clazz,
                                        final VariableElement field,
                                        final VariableElement parameter) {
        final var value = new CIdentifierTree(parameter.getSimpleName());
        value.setSymbol(parameter);
        value.setType(parameter.asType());
        return new CExpressionStatementTree(new CBinaryExpressionTree(
                fieldAccess(clazz, field),
                Tag.ASSIGN,
                value
        ));
    }

    /** {@code super();}: Lombok needs a constructor without parameters in the superclass. */
    private StatementTree superCall(final ClassSymbol clazz) {
        final var superClass = clazz.getSuperclass().asTypeElement();
        final var superConstructor = ElementFilter.constructorsIn(superClass.getEnclosedElements()).stream()
                .filter(constructor -> constructor.getParameters().isEmpty())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Lombok: the superclass " + superClass.getQualifiedName() + " of " + clazz.getQualifiedName()
                                + " has no constructor without parameters"));

        final var selector = new CFieldAccessExpressionTree(
                thisExpression(clazz),
                new CIdentifierTree(Constants.SUPER)
        );
        selector.setType(superClass.asType());

        final var invocation = TreeMaker.methodInvocationTree(selector, List.of(), List.of(), -1, -1);
        invocation.setMethodType((ExecutableType) superConstructor.asType());
        return new CExpressionStatementTree(invocation);
    }
}
