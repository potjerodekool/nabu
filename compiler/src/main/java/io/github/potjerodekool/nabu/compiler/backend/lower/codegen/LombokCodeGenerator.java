package io.github.potjerodekool.nabu.compiler.backend.lower.codegen;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.frontend.desugar.lambda.TypeExpressionCreator;
import io.github.potjerodekool.nabu.compiler.impl.CompilerContextImpl;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokMembers;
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
                statements.add(assign(clazz, member.fields().getFirst(), method.getParameters().getFirst()));
                statements.add(new CReturnStatementTree(null, -1, -1));
            }
            case CONSTRUCTOR -> {
                kind = Kind.CONSTRUCTOR;
                final var voidTree = TreeMaker.primitiveTypeTree(PrimitiveTypeTree.Kind.VOID, -1, -1);
                voidTree.setType(compilerContext.getTypes().getNoType(TypeKind.VOID));
                returnType = voidTree;
                statements.add(superCall(clazz));
                statements.addAll(fieldInitializers(clazz, declaration));
                for (int i = 0; i < member.fields().size(); i++) {
                    statements.add(assign(clazz, member.fields().get(i), method.getParameters().get(i)));
                }
                statements.add(new CReturnStatementTree(null, -1, -1));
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
        for (final var field : TreeFilter.fieldsIn(declaration.getEnclosedElements())) {
            if (field.hasFlag(Flags.STATIC)
                    || field.getValue() == null
                    || field.getValue() instanceof LiteralExpressionTree
                    || !(field.getValue() instanceof ExpressionTree value)) {
                continue;
            }
            final var symbol = field.getName().getSymbol();
            if (symbol instanceof VariableElement variable) {
                statements.add(new CExpressionStatementTree(new CBinaryExpressionTree(
                        fieldAccess(clazz, variable),
                        Tag.ASSIGN,
                        value
                )));
            }
        }
        return statements;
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
