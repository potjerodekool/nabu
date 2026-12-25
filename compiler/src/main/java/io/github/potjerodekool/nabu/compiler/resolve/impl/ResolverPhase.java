package io.github.potjerodekool.nabu.compiler.resolve.impl;

import java.util.LinkedHashMap;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.VariableSymbol;
import io.github.potjerodekool.nabu.lang.model.element.*;
import io.github.potjerodekool.nabu.lang.model.element.builder.AnnotationBuilder;
import io.github.potjerodekool.nabu.compiler.type.impl.CClassType;
import io.github.potjerodekool.nabu.compiler.type.impl.CMethodType;
import io.github.potjerodekool.nabu.compiler.type.impl.UndetVarType;
import io.github.potjerodekool.nabu.log.Logger;
import io.github.potjerodekool.nabu.resolve.ClassElementLoader;
import io.github.potjerodekool.nabu.compiler.resolve.method.MethodResolver;
import io.github.potjerodekool.nabu.resolve.scope.*;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.compiler.ast.symbol.builder.impl.VariableSymbolBuilderImpl;
import io.github.potjerodekool.nabu.tools.Constants;
import io.github.potjerodekool.nabu.compiler.ast.symbol.Completer;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ErrorSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.compiler.impl.CompilerContextImpl;
import io.github.potjerodekool.nabu.tree.*;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;
import io.github.potjerodekool.nabu.tree.element.Function;
import io.github.potjerodekool.nabu.tree.element.Kind;
import io.github.potjerodekool.nabu.tree.expression.*;
import io.github.potjerodekool.nabu.tree.statement.*;
import io.github.potjerodekool.nabu.type.*;
import io.github.potjerodekool.nabu.util.Pair;
import io.github.potjerodekool.nabu.util.Types;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

public class ResolverPhase extends AbstractTreeVisitor<Object, Scope> {

    private static final Logger logger = Logger.getLogger(ResolverPhase.class.getName());
    private final CompilerContextImpl compilerContext;
    private final ClassElementLoader loader;
    private final Types types;
    private final MethodResolver methodResolver;
    private final PhaseUtils phaseUtils;

    public ResolverPhase(final CompilerContextImpl compilerContext) {
        this.compilerContext = compilerContext;
        this.loader = compilerContext.getClassElementLoader();
        this.types = compilerContext.getTypes();
        this.methodResolver = compilerContext.getMethodResolver();
        this.phaseUtils = new PhaseUtils(compilerContext);
    }

    public static CompilationUnit resolvePhase(final CompilationUnit compilationUnit,
                                               final CompilerContext compilerContext) {
        final var resolverPhase = new ResolverPhase((CompilerContextImpl) compilerContext);
        resolverPhase.acceptTree(compilationUnit, null);
        inferPermittedSubclasses(compilationUnit);
        return compilationUnit;
    }

    /**
     * A sealed class without permits clause permits the classes of the same compilation unit that extend or
     * implement it directly (JLS 8.1.6).
     */
    private static void inferPermittedSubclasses(final CompilationUnit compilationUnit) {
        final var declarations = new java.util.ArrayList<ClassDeclaration>();
        collectClasses(compilationUnit.getClasses(), declarations);

        for (final var declaration : declarations) {
            if (!declaration.getPermits().isEmpty()
                    || !(declaration.getClassSymbol() instanceof ClassSymbol sealed)
                    || !io.github.potjerodekool.nabu.lang.Flags.hasFlag(sealed.getFlags(),
                    io.github.potjerodekool.nabu.lang.Flags.SEALED)) {
                continue;
            }

            final var permitted = new java.util.ArrayList<Symbol>();
            for (final var other : declarations) {
                if (other != declaration
                        && other.getClassSymbol() instanceof ClassSymbol subclass
                        && extendsDirectly(subclass, sealed)) {
                    permitted.add(subclass);
                }
            }
            sealed.setPermitted(permitted);
        }
    }

    private static void collectClasses(final java.util.List<? extends Tree> trees,
                                       final java.util.List<ClassDeclaration> result) {
        for (final var tree : trees) {
            if (tree instanceof ClassDeclaration classDeclaration) {
                result.add(classDeclaration);
                collectClasses(classDeclaration.getEnclosedElements(), result);
            }
        }
    }

    private static boolean extendsDirectly(final ClassSymbol subclass,
                                           final ClassSymbol superType) {
        final var superclass = subclass.getSuperclass();
        if (superclass != null && superclass.asElement() == superType) {
            return true;
        }
        return subclass.getInterfaces().stream()
                .anyMatch(type -> type.asElement() == superType);
    }

    @Override
    public Object defaultAnswer(final Tree tree, final Scope param) {
        return tree;
    }

    @Override
    public Object visitCompilationUnit(final CompilationUnit compilationUnit,
                                       final Scope scope) {
        final var globalScope = createScope(compilationUnit);
        completeClassesBottomUp(compilationUnit.getClasses());
        return super.visitCompilationUnit(compilationUnit, globalScope);
    }

    private void completeClassesBottomUp(final java.util.List<ClassDeclaration> classDeclarations) {
        classDeclarations.forEach(classDeclaration -> {
            // Snapshot: het completeren van een geneste klasse (en van de klasse
            // zelf, hieronder) kan leden aan de enclosed-elements-lijst toevoegen
            // — itereren over de live lijst gaf dan ConcurrentModificationException
            // zodra een CU een geneste klasse/interface bevatte (bv. picocli).
            java.util.List.copyOf(classDeclaration.getEnclosedElements())
                    .forEach(enclosed -> {
                        if (enclosed instanceof ClassDeclaration nestedClass) {
                            completeClassesBottomUp(java.util.List.of(nestedClass));
                        }
                    });
            final var clazz = (ClassSymbol) classDeclaration.getClassSymbol();

            if (clazz != null) {
                clazz.complete();
            }
        });
    }

    private Scope createScope(final CompilationUnit compilationUnit) {
        return new GlobalScope(compilationUnit, compilerContext);
    }

    @Override
    public Object visitVariableType(final VariableTypeTree variableType, final Scope scope) {
        if (variableType.getType() == null) {
            variableType.setType(types.getVariableType(null));
        }
        return defaultAnswer(variableType, scope);
    }

    @Override
    public Object visitPackageDeclaration(final PackageDeclaration packageDeclaration, final Scope scope) {
        scope.setPackageElement(packageDeclaration.getPackageElement());
        return null;
    }

    @Override
    public Object visitImportItem(final ImportItem importItem,
                                  final Scope scope) {
        if (importItem.getSymbol() != null && !importItem.getSymbol().isError()) {
            return importItem;
        }

        if (importItem.isStarImport()) {
            final var symbol = loader.loadClass(scope.findModuleElement(), importItem.getClassOrPackageName());
            if (symbol != null) {
                importItem.setSymbol(symbol);
            }
            return importItem;
        }

        final var classOrPackageName = importItem.getClassOrPackageName();
        var clazz = loader.loadClass(scope.findModuleElement(), classOrPackageName);

        if (clazz == null && classOrPackageName.contains(".")) {
            final var parts = classOrPackageName.split("\\.");

            for (var splitIndex = 1; splitIndex < parts.length && clazz == null; splitIndex++) {
                final var pkg = String.join(".", java.util.Arrays.copyOfRange(parts, 0, splitIndex));
                final var nestedName = String.join("$", java.util.Arrays.copyOfRange(parts, splitIndex, parts.length));

                clazz = loader.loadClass(scope.findModuleElement(), pkg + "." + nestedName);
            }
        }

        if (clazz != null) {
            importItem.setSymbol(clazz);
        }

        return importItem;
    }

    @Override
    public Object visitClass(final ClassDeclaration classDeclaration,
                             final Scope scope) {

        classDeclaration.getModifiers().getAnnotations().forEach(annotation ->
                acceptTree(annotation, scope));

        final var clazz = (ClassSymbol) classDeclaration.getClassSymbol();

        if (clazz == null) {
            //In case of new class expression
            return null;
        }

        clazz.complete();

        // Een lokale klasse (JLS 14.3) is geen member: ze is alleen zichtbaar
        // in de omsluitende methode. Definieer haar in de huidige scope zodat
        // `new Adder()` haar via resolveType vindt.
        if (clazz.getNestingKind() == NestingKind.LOCAL && scope != null) {
            scope.define(clazz);
        }

        compilerContext.getEnumUsageMap().registerClass(classDeclaration);

        final var classScope = new SymbolScope((DeclaredType) clazz.asType(), scope);

        final var interfaces = classDeclaration.getImplementing().stream()
                .map(it -> {
                    acceptTree(it, classScope);
                    return it.getType();
                }).toList();

        // Een anonieme klasse heeft geen implements-clausule; haar interface
        // komt uit de new-expressie (zie visitNewClass).
        if (!interfaces.isEmpty() || clazz.getNestingKind() != NestingKind.ANONYMOUS) {
            clazz.setInterfaces(interfaces);
        }

        final var permits = classDeclaration.getPermits().stream()
                .map(permit -> {
                            acceptTree(permit, classScope);
                            return (Symbol) permit.getType()
                                    .asTypeElement();
                        }
                ).toList();

        clazz.setPermitted(permits);

        classDeclaration.getEnclosedElements()
                .forEach(enclosingElement ->
                        acceptTree(enclosingElement, classScope));

        final var typeParameters = classDeclaration.getTypeParameters().stream()
                .map(typeParameter -> (Element)
                        acceptTree(typeParameter, classScope))
                .map(Element::asType)
                .toList();

        final var declaredType = (CClassType) clazz.asType();
        declaredType.setTypeArguments(typeParameters);

        return null;
    }

    @Override
    public Object visitFunction(final Function function,
                                final Scope scope) {
        var method = function.getMethodSymbol();

        if (method == null) {
            final var currentClass = scope.getCurrentClass();

            if (currentClass instanceof io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol classSymbol) {
                classSymbol.complete();
                method = function.getMethodSymbol();
            }
        }

        final var functionScope = new FunctionScope(scope, method);

        if (method != null && !method.isStatic()) {
            final var type = method.getEnclosingElement().asType();

            final var thisVariable = new VariableSymbolBuilderImpl()
                    .kind(ElementKind.LOCAL_VARIABLE)
                    .simpleName(Constants.THIS)
                    .type(type)
                    .build();

            functionScope.define(thisVariable);
        }

        return super.visitFunction(function, functionScope);
    }

    @Override
    public Object visitVariableDeclaratorStatement(final VariableDeclaratorTree variableDeclaratorStatement,
                                                   final Scope scope) {
        final var isVariableType = variableDeclaratorStatement.getVariableType() instanceof VariableTypeTree;

        if (isVariableType) {
            if (variableDeclaratorStatement.getValue() != null) {
                acceptTree(variableDeclaratorStatement.getValue(), scope);
            }
            acceptTree(variableDeclaratorStatement.getVariableType(), scope);
        } else {
            if (variableDeclaratorStatement.getVariableType() != null) {
                acceptTree(variableDeclaratorStatement.getVariableType(), scope);
            }

            if (variableDeclaratorStatement.getValue() != null) {
                final var variableType = variableDeclaratorStatement.getVariableType().getType();

                if (variableDeclaratorStatement.getValue() instanceof MemberReference memberReference) {
                    acceptTree(memberReference, scope);
                    final var lambda = memberReferenceToLambda(memberReference, variableType);
                    if (lambda != null) {
                        variableDeclaratorStatement.setValue(lambda);
                    }
                }

                // `int[][] x = {{1}}`: an initializer without `new` has the
                // variable's type (and passes the component type down).
                if (variableDeclaratorStatement.getValue() instanceof NewArrayExpression initializer
                        && initializer.getElementType() == null && initializer.getType() == null
                        && variableType instanceof ArrayType) {
                    initializer.setType(variableType);
                }
                lambdaCheck(variableDeclaratorStatement.getValue(), variableType);
                // The variables of a pattern in the initializer of a field are defined in a scope of their own,
                // not in the scope of the class.
                final var valueScope = variableDeclaratorStatement.getKind() == Kind.FIELD
                        ? new LocalScope(scope)
                        : scope;
                acceptTree(variableDeclaratorStatement.getValue(), valueScope);
                // Net als bij een methode-argument: met het doeltype bekend
                // de impliciete parameters typeren en de body opnieuw
                // resolven. In `Comparator<String> c = (a, b) -> a.length()`
                // bleef `a.length()` anders onopgelost en de body leeg.
                if (variableType instanceof DeclaredType
                        && variableType.asTypeElement() != null
                        && variableType.asTypeElement().isFunctionalInterface()) {
                    for (final var lambda : targetTypedLambdas(variableDeclaratorStatement.getValue())) {
                        resetImplicitLambdaParameters(lambda);
                        postResolve(lambda, variableType, scope);
                    }
                }
            }
        }

        TypeMirror type;

        if (variableDeclaratorStatement.getVariableType() != null) {
            type = variableDeclaratorStatement.getVariableType().getType();
        } else {
            type = variableDeclaratorStatement.getType();
        }

        if (type instanceof VariableType) {
            if (variableDeclaratorStatement.getValue() == null) {
                type = types.getErrorType("error");
            } else {
                final var interferedType = compilerContext.getTreeUtils().typeOf(variableDeclaratorStatement.getValue());
                type = types.getVariableType(interferedType);
            }
            variableDeclaratorStatement.getVariableType().setType(type);
            variableDeclaratorStatement.setType(type);
        }

        if (!(variableDeclaratorStatement.getKind() == Kind.FIELD
                || variableDeclaratorStatement.getKind() == Kind.ENUM_CONSTANT)) {

            if (variableDeclaratorStatement.getKind() == Kind.LOCAL_VARIABLE) {
                final var symbol = phaseUtils.createVariable(variableDeclaratorStatement);
                variableDeclaratorStatement.getName().setSymbol(symbol);
                scope.define(symbol);
            } else if (variableDeclaratorStatement.getKind() == Kind.PARAMETER) {
                var symbol = variableDeclaratorStatement.getName().getSymbol();

                if (symbol == null) {
                    //Should only occur with lambda parameters.
                    symbol = phaseUtils.createVariable(variableDeclaratorStatement);
                    variableDeclaratorStatement.getName().setSymbol(symbol);
                    scope.define(symbol);
                }
            }
        }

        final var symbol = (VariableSymbol) variableDeclaratorStatement.getName().getSymbol();

        // TypeEnter already built the annotations of a field, enum constant or record component, including
        // enum constants (`@ManyToOne(fetch = FetchType.EAGER)`), nested annotations and constants. The attribute
        // values built below only know literals, arrays of literals and class literals, so they dropped the rest.
        final boolean enteredByTypeEnter = symbol != null
                && (symbol.getKind() == ElementKind.FIELD
                || symbol.getKind() == ElementKind.ENUM_CONSTANT
                || symbol.getKind() == ElementKind.RECORD_COMPONENT)
                && !variableDeclaratorStatement.getAnnotations().isEmpty()
                && symbol.getAnnotationMirrors().size() == variableDeclaratorStatement.getAnnotations().size();

        if (symbol != null && !enteredByTypeEnter) {
            // Filter null-annotaties (optredend bij niet-resolvebare annotaties)
            final var annotations = variableDeclaratorStatement.getAnnotations().stream()
                    .map(annotation -> (CompoundAttribute)
                            acceptTree(annotation, scope))
                    .filter(Objects::nonNull)
                    .toList();

            symbol.setAnnotations(annotations);
        }

        return null;
    }

    /** Laat postResolve de impliciete parameters opnieuw (getypeerd) definiëren. */
    private static void resetImplicitLambdaParameters(final LambdaExpressionTree lambda) {
        for (final var variable : lambda.getVariables()) {
            if (variable instanceof IdentifierTree identifier) {
                identifier.setSymbol(null);
            } else if (variable instanceof VariableDeclaratorTree declarator
                    && declarator.getVariableType() == null) {
                // `b -> ...`: an implicit parameter as a declarator without a
                // type. Its symbol from the untyped first pass kept an error
                // type (in `a -> b -> a + b` the sum became a string concat).
                declarator.getName().setSymbol(null);
            }
        }
    }

    /**
     * The SAM method as a member of the functional interface type. The method
     * can be declared in a generic superinterface: {@code BinaryOperator<Integer>}
     * inherits {@code apply(T, U)} from {@code BiFunction<T, U, R>}, and
     * asMemberOf on {@code BinaryOperator<Integer>} left {@code U} unsubstituted.
     * The supertype that declares the method carries the substituted
     * arguments ({@code BiFunction<Integer, Integer, Integer>}).
     */
    private ExecutableType samMemberType(final DeclaredType functionalType, final ExecutableElement sam) {
        DeclaredType container = functionalType;
        if (sam.getEnclosingElement() instanceof TypeElement owner
                && functionalType.asTypeElement() != null
                && !owner.getQualifiedName().equals(functionalType.asTypeElement().getQualifiedName())) {
            final var bindings = typeArgumentBindings(functionalType);
            final var ownerBindings = bindingsFor(functionalType.asTypeElement(), bindings, owner,
                    new java.util.HashSet<>());
            if (ownerBindings != null) {
                final var ownerArguments = new ArrayList<TypeMirror>();
                for (final var parameter : owner.getTypeParameters()) {
                    final var argument = ownerBindings.get(parameter.getSimpleName());
                    if (argument == null) {
                        ownerArguments.clear();
                        break;
                    }
                    ownerArguments.add(argument);
                }
                if (ownerArguments.size() == owner.getTypeParameters().size() && !ownerArguments.isEmpty()) {
                    container = types.getDeclaredType(owner, ownerArguments.toArray(TypeMirror[]::new));
                }
            }
        }
        return (ExecutableType) types.asMemberOf(container, sam);
    }

    /** Type parameter name of the type's element to its type argument. */
    private static java.util.Map<String, TypeMirror> typeArgumentBindings(final DeclaredType type) {
        final var bindings = new java.util.HashMap<String, TypeMirror>();
        final var parameters = type.asTypeElement().getTypeParameters();
        final var arguments = type.getTypeArguments();
        for (int i = 0; i < Math.min(parameters.size(), arguments.size()); i++) {
            bindings.put(parameters.get(i).getSimpleName(), arguments.get(i));
        }
        return bindings;
    }

    /**
     * The bindings of {@code owner}'s type parameters, following the
     * superinterfaces from {@code element} (whose parameters are bound as in
     * {@code bindings}); null if {@code owner} is not a supertype.
     */
    private java.util.Map<String, TypeMirror> bindingsFor(final TypeElement element,
                                                          final java.util.Map<String, TypeMirror> bindings,
                                                          final TypeElement owner,
                                                          final java.util.Set<String> seen) {
        if (element.getQualifiedName().equals(owner.getQualifiedName())) {
            return bindings;
        }
        if (!seen.add(element.getQualifiedName())) {
            return null;
        }
        for (final var supertype : element.getInterfaces()) {
            if (!(supertype instanceof DeclaredType declaredSupertype)
                    || declaredSupertype.asTypeElement() == null) {
                continue;
            }
            final var superElement = declaredSupertype.asTypeElement();
            final var superParameters = superElement.getTypeParameters();
            final var superArguments = declaredSupertype.getTypeArguments();
            final var superBindings = new java.util.HashMap<String, TypeMirror>();
            for (int i = 0; i < Math.min(superParameters.size(), superArguments.size()); i++) {
                superBindings.put(superParameters.get(i).getSimpleName(),
                        substituteTypeVariables(superArguments.get(i), bindings));
            }
            final var found = bindingsFor(superElement, superBindings, owner, seen);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private TypeMirror substituteTypeVariables(final TypeMirror type, final java.util.Map<String, TypeMirror> bindings) {
        if (type instanceof TypeVariable typeVariable && typeVariable.asElement() != null) {
            final var bound = bindings.get(typeVariable.asElement().getSimpleName());
            return bound != null ? bound : type;
        }
        if (type instanceof DeclaredType declaredType && declaredType.asTypeElement() != null
                && !declaredType.getTypeArguments().isEmpty()) {
            final var arguments = declaredType.getTypeArguments().stream()
                    .map(argument -> substituteTypeVariables(argument, bindings))
                    .toArray(TypeMirror[]::new);
            return types.getDeclaredType(declaredType.asTypeElement(), arguments);
        }
        return type;
    }

    /**
     * The lambdas that get the type of {@code value} as target type: the value itself or, in a conditional
     * expression or between parentheses, the branches.
     */
    private static List<LambdaExpressionTree> targetTypedLambdas(final Tree value) {
        final var result = new ArrayList<LambdaExpressionTree>();
        collectTargetTypedLambdas(value, result);
        return result;
    }

    private static void collectTargetTypedLambdas(final Tree value,
                                                  final List<LambdaExpressionTree> result) {
        if (value instanceof LambdaExpressionTree lambda) {
            result.add(lambda);
        } else if (value instanceof ConditionalExpressionTree conditional) {
            collectTargetTypedLambdas(conditional.getTrueExpression(), result);
            collectTargetTypedLambdas(conditional.getFalseExpression(), result);
        } else if (value instanceof ParenthesizedExpression parenthesized) {
            collectTargetTypedLambdas(parenthesized.getExpression(), result);
        }
    }

    private void lambdaCheck(final Tree value, final TypeMirror variableType) {
        for (final var lambda : targetTypedLambdas(value)) {
            lambdaCheckLambda(lambda, variableType);
        }
    }

    private void lambdaCheckLambda(final Tree value, final TypeMirror variableType) {
        if (value instanceof LambdaExpressionTree lambdaExpressionTree) {
            final var typeElement = variableType != null ? variableType.asTypeElement() : null;

            if (typeElement == null || !typeElement.isFunctionalInterface()) {
                return;
            }

            final var functionalMethod = typeElement.findFunctionalMethod();

            if (functionalMethod == null) {
                return;
            }

            final var executableType = samMemberType((DeclaredType) variableType, functionalMethod);
            lambdaExpressionTree.setLambdaMethodType(executableType);
            lambdaExpressionTree.setType(variableType);
        }
    }


    @Override
    public Object visitArrayAccess(final ArrayAccessExpressionTree arrayAccessExpressionTree,
                                   final Scope scope) {
        acceptTree(arrayAccessExpressionTree.getExpression(), scope);
        acceptTree(arrayAccessExpressionTree.getIndex(), scope);

        var expressionType = arrayAccessExpressionTree.getExpression().getType();

        // `final var names = a.value(); names[0]`: the type of a `var` variable is a wrapper around the inferred type
        if (expressionType instanceof io.github.potjerodekool.nabu.type.VariableType variableType
                && variableType.getInterferedType() != null) {
            expressionType = variableType.getInterferedType();
        }

        if (expressionType instanceof ArrayType arrayType) {
            arrayAccessExpressionTree.setType(arrayType.getComponentType());
        }

        return defaultAnswer(arrayAccessExpressionTree, scope);
    }

    @Override
    public Object visitWildCardExpression(final WildcardExpressionTree wildCardExpression, final Scope scope) {
        final TypeMirror type;

        type = switch (wildCardExpression.getBoundKind()) {
            case UNBOUND -> types.getWildcardType(null, null);
            case EXTENDS -> {
                final var extendsBound = resolveBoundType(wildCardExpression.getBound(), scope);
                yield types.getWildcardType(extendsBound, null);

            }
            case SUPER -> {
                final var superBound = resolveBoundType(wildCardExpression.getBound(), scope);
                yield types.getWildcardType(null, superBound);
            }
        };

        wildCardExpression.setType(type);
        return defaultAnswer(wildCardExpression, scope);
    }

    private TypeMirror resolveBoundType(final io.github.potjerodekool.nabu.tree.expression.ExpressionTree bound,
                                        final Scope scope) {
        final var result = acceptTree(bound, scope);
        if (result instanceof TypeMirror typeMirror) {
            return typeMirror;
        }
        return result instanceof io.github.potjerodekool.nabu.tree.expression.ExpressionTree expressionTree
                ? expressionTree.getType()
                : null;
    }

    public Object visitIfStatement(final IfStatementTree ifStatementTree, final Scope scope) {
        final var builder = ifStatementTree.builder();
        final var expression = (ExpressionTree) acceptTree(ifStatementTree.getExpression(), scope);
        builder.expression(expression);

        acceptTree(ifStatementTree.getThenStatement(), scope);

        if (ifStatementTree.getElseStatement() != null) {
            acceptTree(ifStatementTree.getElseStatement(), scope);
        }

        return builder.build();
    }

    @Override
    public Object visitTryStatement(final TryStatementTree tryStatement, final Scope scope) {
        if (tryStatement.getBody() != null) {
            acceptTree(tryStatement.getBody(), scope);
        }

        for (final CatchTree catcher : tryStatement.getCatchers()) {
            visitCatch(catcher, scope);
        }

        if (tryStatement.getFinalizer() != null) {
            acceptTree(tryStatement.getFinalizer(), scope);
        }

        return null;
    }

    @Override
    public Object visitCatch(final CatchTree catcher, final Scope scope) {
        if (catcher.getVariable() != null) {
            acceptTree(catcher.getVariable(), scope);
        }
        if (catcher.getBody() != null) {
            acceptTree(catcher.getBody(), scope);
        }
        return null;
    }

    /**
     * Type van een unaire expressie (JLS §15.14-15.15): {@code !x} is boolean,
     * {@code ++x}/{@code x--} houden het type van de variabele, {@code -x},
     * {@code +x} en {@code ~x} het (unboxed, gepromoveerde) operandtype. Zonder
     * type faalde de overload-keuze voor een argument als {@code pos++}.
     */
    @Override
    public Object visitUnaryExpression(final UnaryExpressionTree unaryExpression, final Scope scope) {
        final Object result = super.visitUnaryExpression(unaryExpression, scope);
        if (unaryExpression.getType() != null) {
            return result;
        }
        final var operandType = compilerContext.getTreeUtils().typeOf(unaryExpression.getExpression());
        final TypeMirror type = switch (unaryExpression.getTag()) {
            case NOT -> types.getPrimitiveType(TypeKind.BOOLEAN);
            case POST_INC, POST_DEC, PRE_INC, PRE_DEC -> operandType;
            default -> {
                if (operandType == null) {
                    yield null;
                }
                final TypeMirror primitive = types.isBoxType(operandType)
                        ? types.unboxedType(operandType) : operandType;
                final TypeKind kind = primitive.getKind();
                yield kind == TypeKind.BYTE || kind == TypeKind.SHORT || kind == TypeKind.CHAR
                        ? types.getPrimitiveType(TypeKind.INT) : primitive;
            }
        };
        if (type != null) {
            unaryExpression.setType(type);
        }
        return result;
    }

    public Object visitBinaryExpression(final BinaryExpressionTree binaryExpression, final Scope scope) {
        if (binaryExpression.getTag() == Tag.ASSIGN
                && !targetTypedLambdas(binaryExpression.getRight()).isEmpty()) {
            // `field = () -> 1`: the lambda has the type of the variable as target type.
            acceptTree(binaryExpression.getLeft(), scope);
            final var targetType = compilerContext.getTreeUtils().typeOf(binaryExpression.getLeft());
            lambdaCheck(binaryExpression.getRight(), targetType);
            acceptTree(binaryExpression.getRight(), scope);
            if (isFunctionalInterface(targetType)) {
                for (final var lambda : targetTypedLambdas(binaryExpression.getRight())) {
                    resetImplicitLambdaParameters(lambda);
                    postResolve(lambda, targetType, scope);
                }
            }
        } else {
            super.visitBinaryExpression(binaryExpression, scope);
        }
        final var leftType = compilerContext.getTreeUtils().typeOf(binaryExpression.getLeft());
        final var rightType = compilerContext.getTreeUtils().typeOf(binaryExpression.getRight());
        var binaryType = switch (binaryExpression.getTag()) {
            case EQ, NE, LT, GT, LE, GE, AND, OR -> types.getPrimitiveType(TypeKind.BOOLEAN);
            case ADD, SUB -> {
                final var module = scope.findModuleElement();
                final var stringType = loader.loadClass(module, Constants.STRING).asType();
                final boolean leftIsString = leftType != null
                        && types.isSameType(leftType, stringType);
                final boolean rightIsString = rightType != null
                        && types.isSameType(rightType, stringType);

                if (isStringConcatContext(binaryExpression, leftType, rightType, leftIsString, rightIsString)) {
                    // String-concat: resultaat blijft String
                    yield leftIsString ? leftType : stringType;
                } else {
                    final TypeMirror promoted = binaryNumericPromotion(leftType, rightType);
                    if (promoted != null) {
                        yield promoted;
                    } else if (leftType != null && leftType.isPrimitiveType()) {
                        yield leftType;
                    } else if (rightType != null && rightType.isPrimitiveType()) {
                        yield rightType;
                    } else {
                        yield null;
                    }
                }
            }
            case MUL, DIV, MOD, BITAND, BITOR, BITXOR -> binaryNumericPromotion(leftType, rightType);
            case LSHIFT, RSHIFT, URSHIFT -> unaryNumericPromotion(leftType);
            default -> null;
        };

        if (binaryType != null) {
            binaryExpression.setType(binaryType);
        } else if (leftType != null
                && rightType != null) {

            if (!types.isSameType(leftType, rightType)) {
                final var transformed = transformBinaryExpression(binaryExpression, leftType, rightType);
                final var module = scope.findModuleElement();
                final var stringType = loader.loadClass(module, Constants.STRING).asType();

                if (types.isSameType(stringType, leftType)
                        || types.isSameType(stringType, rightType)) {
                    binaryExpression.setType(leftType);
                } else {
                    binaryExpression.setType(leftType);
                }
            } else {
                binaryExpression.setType(leftType);
            }
        }

        return defaultAnswer(binaryExpression, scope);
    }

    @Override
    public Object visitConditionalExpression(final ConditionalExpressionTree conditionalExpression,
                                             final Scope scope) {
        super.visitConditionalExpression(conditionalExpression, scope);

        final var treeUtils = compilerContext.getTreeUtils();
        final var trueType = treeUtils.typeOf(conditionalExpression.getTrueExpression());
        final var falseType = treeUtils.typeOf(conditionalExpression.getFalseExpression());

        if (trueType == null && falseType == null) {
            return defaultAnswer(conditionalExpression, scope);
        }

        TypeMirror resultType;

        final var numericType = numericConditionalType(conditionalExpression, trueType, falseType);
        if (numericType != null) {
            conditionalExpression.setType(numericType);
            return defaultAnswer(conditionalExpression, scope);
        }

        if (trueType == null) {
            resultType = falseType;
        } else if (falseType == null || types.isSameType(trueType, falseType)) {
            resultType = trueType;
        } else if (types.isSubType(trueType, falseType)) {
            resultType = falseType;
        } else if (types.isSubType(falseType, trueType)) {
            resultType = trueType;
        } else if (trueType.isPrimitiveType()
                && !falseType.isPrimitiveType()) {
            // Boxed-andere kant: het resultaat is de primitieve kant
            resultType = trueType;
        } else if (!trueType.isPrimitiveType()
                && falseType.isPrimitiveType()) {
            resultType = falseType;
        } else {
            resultType = trueType;
        }

        conditionalExpression.setType(resultType);
        return defaultAnswer(conditionalExpression, scope);
    }

    /**
     * JLS 15.25.2: the type of a conditional expression whose operands are numeric and of different types, or null
     * if the other rules apply. byte and short give short; a byte, short or char with an int constant that fits in
     * it gives that type; else binary numeric promotion ({@code b ? 1 : 2.0} is a double).
     */
    private TypeMirror numericConditionalType(final ConditionalExpressionTree conditional,
                                              final TypeMirror trueType,
                                              final TypeMirror falseType) {
        final var left = unboxedPrimitive(trueType);
        final var right = unboxedPrimitive(falseType);
        if (left == null || right == null
                || left.getKind() == TypeKind.BOOLEAN || right.getKind() == TypeKind.BOOLEAN
                || left.getKind() == right.getKind()) {
            return null;
        }
        final var l = left.getKind();
        final var r = right.getKind();
        if ((l == TypeKind.BYTE && r == TypeKind.SHORT) || (l == TypeKind.SHORT && r == TypeKind.BYTE)) {
            return types.getPrimitiveType(TypeKind.SHORT);
        }
        if (isNarrowKind(l) && r == TypeKind.INT && fitsConstant(conditional.getFalseExpression(), l)) {
            return left;
        }
        if (isNarrowKind(r) && l == TypeKind.INT && fitsConstant(conditional.getTrueExpression(), r)) {
            return right;
        }
        return binaryNumericPromotion(left, right);
    }

    private static boolean isNarrowKind(final TypeKind kind) {
        return kind == TypeKind.BYTE || kind == TypeKind.SHORT || kind == TypeKind.CHAR;
    }

    private static boolean fitsConstant(final ExpressionTree expression,
                                        final TypeKind kind) {
        if (!(expression instanceof LiteralExpressionTree literal) || !(literal.getLiteral() instanceof Integer value)) {
            return false;
        }
        return switch (kind) {
            case BYTE -> value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE;
            case SHORT -> value >= Short.MIN_VALUE && value <= Short.MAX_VALUE;
            case CHAR -> value >= Character.MIN_VALUE && value <= Character.MAX_VALUE;
            default -> false;
        };
    }

    /**
     * String-concat-detectie voor ADD: een String-operand maakt de expressie
     * een concatenatie (Java-semantiek: string-conversie). Zonder deze
     * check werd `"x" + 1` als int getypeerd, waardoor de method-resolver
     * de verkeerde overloads koos ('Argument 1: expected I, but found R').
     */
    private boolean isStringConcatContext(final BinaryExpressionTree binaryExpression,
                                          final TypeMirror leftType,
                                          final TypeMirror rightType,
                                          final boolean leftIsString,
                                          final boolean rightIsString) {
        if (binaryExpression.getTag() != Tag.ADD) {
            return false;
        }
        return leftIsString || rightIsString;
    }


    @Override
    public Object visitTypeIdentifier(final TypeApplyTree typeIdentifier,
                                      final Scope scope) {
        var type = typeIdentifier.getType();

        if (type != null && !isErrorType(type)) {
            return defaultAnswer(typeIdentifier, scope);
        }

        type = null;

        final var clazz = typeIdentifier.getClazz();
        final var name = TreeUtils.getClassName(clazz);

        if (type == null) {
            type = resolveType(name, scope);
        }

        if (type == null) {
            type = compilerContext.getTypes().getErrorType(name);
        }

        if (typeIdentifier.getTypeParameters() != null) {
            final var typeParams = typeIdentifier.getTypeParameters().stream()
                    .map(typeParam -> acceptTree(typeParam, scope))
                    .map(typeParam -> (ExpressionTree) typeParam)
                    .map(ExpressionTree::getType)
                    .toArray(TypeMirror[]::new);

            type = types.getDeclaredType(
                    type.asTypeElement(),
                    typeParams
            );
        }

        if (type.asTypeElement() instanceof Symbol symbol
                && symbol.isError()
                && !(type instanceof ErrorType)) {
            symbol.setError(false);
        }

        typeIdentifier.setType(type);

        return defaultAnswer(typeIdentifier, scope);
    }

    private TypeMirror resolveType(final String name,
                                   final Scope scope) {
        TypeMirror type = scope.resolveType(name);

        if (type == null && name.contains(".") && !name.startsWith(".") && !name.endsWith(".")) {
            // Geneste referentie zoals Map.Entry: resolveer de qualifier en
            // zoek daarna het lidtype ervan.
            final var lastDot = name.lastIndexOf('.');
            final var qualifier = name.substring(0, lastDot);
            final var simple = name.substring(lastDot + 1);

            final var qualifierType = resolveType(qualifier, scope);

            if (qualifierType != null
                    && qualifierType.asTypeElement() != null
                    && !qualifierType.isError()) {
                final var memberOptional = ElementFilter.elements(
                                qualifierType.asTypeElement(),
                                element ->
                                        element.getKind().isClass()
                                                || element.getKind().isInterface()
                                                || element.getKind() == ElementKind.ENUM
                                                || element.getKind() == ElementKind.ANNOTATION_TYPE,
                                TypeElement.class
                        ).stream()
                        .filter(elem -> elem.getSimpleName().contentEquals(simple))
                        .findFirst();

                if (memberOptional.isPresent()) {
                    type = memberOptional.get().asType();
                }
            }
        }

        if (type == null && scope.getCurrentClass() instanceof ClassSymbol currentClass) {
            type = findMemberTypeInTopLevelClass(currentClass, name);
        }

        if (type == null) {
            final var resolvedClass = loader.loadClass(
                    scope.findModuleElement(),
                    name
            );

            if (resolvedClass != null) {
                type = resolvedClass.asType();
            }
        }

        return type;
    }

    private TypeMirror findMemberTypeInTopLevelClass(final ClassSymbol currentClass,
                                                     final String name) {
        ClassSymbol topLevel = currentClass;
        while (topLevel.getEnclosingElement() instanceof ClassSymbol enclosingSymbol) {
            topLevel = enclosingSymbol;
        }

        return searchMemberTypes(topLevel, name);
    }

    private TypeMirror searchMemberTypes(final ClassSymbol type,
                                         final String name) {
        final var members = type.getEnclosedElements();
        if (members == null) {
            return null;
        }

        for (final var member : members) {
            if (member instanceof ClassSymbol memberSymbol
                    && (memberSymbol.getKind().isClass()
                    || memberSymbol.getKind().isInterface()
                    || memberSymbol.getKind() == ElementKind.ENUM
                    || memberSymbol.getKind() == ElementKind.ANNOTATION_TYPE)) {
                if (memberSymbol.getSimpleName().contentEquals(name)) {
                    return memberSymbol.asType();
                }
                final var nested = searchMemberTypes(memberSymbol, name);
                if (nested != null) {
                    return nested;
                }
            }
        }
        return null;
    }

    @Override
    public Object visitLambdaExpression(final LambdaExpressionTree lambdaExpression,
                                        final Scope scope) {

        final var lambdaMethodType = lambdaExpression.getLambdaMethodType();

        if (lambdaExpression.getParameterKind() == LambdaExpressionTree.ParameterKind.EXPLICIT) {
            final var variables = lambdaExpression.getVariables();
            final var allParamsTyped = variables.stream()
                    .allMatch(v -> v instanceof VariableDeclaratorTree vd
                            && vd.getVariableType() != null);
            if (lambdaMethodType == null) {
                final var lambdaScope = new LocalScope(scope);
                variables.forEach(variable -> acceptTree(variable, lambdaScope));
                defineBoundReceiver(lambdaExpression, lambdaScope);
                acceptLambdaBody(lambdaExpression, lambdaScope, null);
            }
            defaultAnswer(lambdaExpression, scope);

            final var parameterTypes = lambdaExpression.getVariables().stream()
                    .map(Tree::getType)
                    .toList();

            final var partialType = new UndetVarType(
                    new CMethodType(
                            null,
                            null,
                            List.of(),
                            null,
                            parameterTypes,
                            List.of()
                    )
            );
            // Een al bekend doeltype (variabele, return; zie lambdaCheck) niet
            // overschrijven: de lambda kreeg anders geen SAM-conversie.
            if (!(lambdaExpression.getType() instanceof DeclaredType)) {
                lambdaExpression.setType(partialType);
            }
        } else {
            // Lambda zonder target type — maak een ongedetermineerd type aan
            // dat tijdens type-inferentie wordt opgelost.
            final var partialType = new UndetVarType(
                    new CMethodType(
                            null,
                            null,
                            List.of(),
                            null,
                            List.of(),
                            List.of()
                    )
            );
            // Een al bekend doeltype (variabele, return; zie lambdaCheck) niet
            // overschrijven: de lambda kreeg anders geen SAM-conversie.
            if (!(lambdaExpression.getType() instanceof DeclaredType)) {
                lambdaExpression.setType(partialType);
            }

            // Definieer de impliciete parameters en bezoek de body, zodat
            // identifiers binnen de lambda op zijn minst met een unknown-type
            // opgelost kunnen worden (postResolve lost ze later in met de
            // effectieve parametertypes).
            final var lambdaScope = new LocalScope(scope);

            lambdaExpression.getVariables().forEach(variable -> {
                if (variable instanceof IdentifierTree identifier) {
                    if (identifier.getSymbol() == null) {
                        final var symbol = new VariableSymbolBuilderImpl()
                                .kind(ElementKind.PARAMETER)
                                .simpleName(identifier.getName())
                                .type(types.getUnknownType())
                                .build();
                        identifier.setSymbol(symbol);
                        identifier.setType(types.getUnknownType());
                        lambdaScope.define(symbol);
                    }
                } else {
                    acceptTree(variable, lambdaScope);
                }
            });

            defineBoundReceiver(lambdaExpression, lambdaScope);
            acceptLambdaBody(lambdaExpression, lambdaScope, null);
        }

        if (lambdaMethodType != null) {
            final var lambdaParameterTypes = lambdaMethodType.getParameterTypes();

            final var variables = lambdaExpression.getVariables();
            for (var variableIndex = 0; variableIndex < variables.size(); variableIndex++) {
                final var variable = variables.get(variableIndex);
                final TypeMirror lambdaParameterType;

                if (variableIndex < lambdaParameterTypes.size()) {
                    lambdaParameterType = captureLambdaParamType(lambdaParameterTypes.get(variableIndex));
                } else {
                    lambdaParameterType = null;
                }

                if (variable instanceof IdentifierTree) {
                    variable.setType(lambdaParameterType);
                } else if (variable instanceof VariableDeclaratorTree varDecl) {
                    if (varDecl.getVariableType() instanceof VariableTypeTree vtt
                            && lambdaParameterType != null) {
                        vtt.setType(lambdaParameterType);
                        varDecl.setType(lambdaParameterType);
                    } else if (lambdaParameterType != null) {
                        varDecl.setType(lambdaParameterType);
                    }
                }
            }

            final var parameterTypes = lambdaExpression.getVariables().stream()
                    .map(variable -> {
                        var variableType = variable.getType();
                        if (variableType == null || variableType.isError()) {
                            variableType = types.getUnknownType();
                        }

                        return variableType;
                    }).toList();

            final var partialType = new UndetVarType(
                    new CMethodType(
                            null,
                            null,
                            List.of(),
                            null,
                            parameterTypes,
                            List.of()
                    )
            );
            // Een al bekend doeltype (variabele, return; zie lambdaCheck) niet
            // overschrijven: de lambda kreeg anders geen SAM-conversie.
            if (!(lambdaExpression.getType() instanceof DeclaredType)) {
                lambdaExpression.setType(partialType);
            }
            lambdaExpression.getVariables().forEach(variable -> {
                if (variable instanceof IdentifierTree identifier) {
                    if (identifier.getSymbol() == null) {
                        final var paramType = identifier.getType();
                        final var symbol = new VariableSymbolBuilderImpl()
                                .kind(ElementKind.PARAMETER)
                                .simpleName(identifier.getName())
                                .type(paramType != null ? paramType : types.getUnknownType())
                                .build();
                        identifier.setSymbol(symbol);
                        scope.define(symbol);
                    }
                } else {
                    acceptTree(variable, scope);
                }
            });
            defineBoundReceiver(lambdaExpression, scope);
            acceptLambdaBody(lambdaExpression, scope, lambdaMethodType.getReturnType());
        }

        return defaultAnswer(lambdaExpression, scope);
    }


    private void postResolve(final LambdaExpressionTree lambdaExpression,
                             final TypeMirror parameterType,
                             final Scope scope) {
        final var method = parameterType.asTypeElement().findFunctionalMethod();
        final var member = samMemberType((DeclaredType) parameterType, method);

        final var lambdaScope = new LocalScope(scope);
        final var variables = lambdaExpression.getVariables();
        final var lambdaParameterTypes = member.getParameterTypes();

        lambdaExpression.setLambdaMethodType(member);

        for (var variableIndex = 0; variableIndex < variables.size(); variableIndex++) {
            final var variable = variables.get(variableIndex);
            final TypeMirror lambdaParameterType;

            if (variableIndex < lambdaParameterTypes.size()) {
                lambdaParameterType = captureLambdaParamType(lambdaParameterTypes.get(variableIndex));
            } else {
                lambdaParameterType = null;
            }

            if (variable instanceof IdentifierTree identifier) {
                identifier.setType(lambdaParameterType);
            } else if (variable instanceof VariableDeclaratorTree varDecl) {
                if (varDecl.getVariableType() instanceof VariableTypeTree vtt
                        && lambdaParameterType != null) {
                    vtt.setType(lambdaParameterType);
                    varDecl.setType(lambdaParameterType);
                } else if (lambdaParameterType != null) {
                    varDecl.setType(lambdaParameterType);
                }
            }
        }

        final var parameterTypes = variables.stream()
                .map(variable -> {
                    var variableType = variable.getType();
                    if (variableType == null || variableType.isError()) {
                        variableType = types.getUnknownType();
                    }
                    return variableType;
                }).toList();

        lambdaExpression.setType(parameterType);

        variables.forEach(variable -> {
            if (variable instanceof IdentifierTree identifier) {
                // (Her)definieer de parameter met het definitieve type. De
                // eerste pass maakte een symbool met UNKNOWN-type; als die
                // symboolref bleef horen, loste de body-herzoek
                // (`w.length()`) niet. `w` belandde hierdoor opnieuw met het
                // opgeloste type in de lambda-scope, zodat de body opnieuw
                // kans krijgt.
                var paramType = identifier.getType();
                if (paramType == null || paramType.isError()) {
                    paramType = types.getUnknownType();
                }
                if (identifier.getSymbol() instanceof VariableSymbol existing
                        && !paramType.isError()
                        && paramType instanceof io.github.potjerodekool.nabu.compiler.type.impl.AbstractType abstractType) {
                    existing.setType(abstractType);
                }
                final var symbol = new VariableSymbolBuilderImpl()
                        .kind(ElementKind.PARAMETER)
                        .simpleName(identifier.getName())
                        .type(paramType)
                        .build();
                identifier.setSymbol(symbol);
                lambdaScope.define(symbol);
            } else {
                acceptTree(variable, lambdaScope);
            }
        });

        defineBoundReceiver(lambdaExpression, lambdaScope);
        acceptLambdaBody(lambdaExpression, lambdaScope, member.getReturnType());

        // A lambda whose body is a lambda (`() -> () -> x`, `a -> b -> a + b`):
        // the inner one gets the SAM's return type as its target, like a
        // lambda in a return statement. Without a target it kept an
        // undetermined type and LambdaToMethod failed.
        final var body = lambdaExpression.getBody();
        final Tree bodyExpression = body instanceof ExpressionStatementTree statement
                ? statement.getExpression() : body;
        final var returnType = member.getReturnType();
        if (bodyExpression instanceof LambdaExpressionTree inner && isFunctionalInterface(returnType)) {
            resetImplicitLambdaParameters(inner);
            postResolve(inner, returnType, lambdaScope);
        }
    }

    private static boolean isFunctionalInterface(final TypeMirror type) {
        return type instanceof DeclaredType && type.asTypeElement() != null
                && type.asTypeElement().isFunctionalInterface();
    }

    /** A lambda in a cast ({@code (Supplier<String>) () -> "x"}) has the cast type as target. */
    @Override
    public Object visitCastExpression(final CastExpressionTree castExpression, final Scope scope) {
        final Object result = super.visitCastExpression(castExpression, scope);
        final var targetType = castExpression.getTargetType() != null
                ? castExpression.getTargetType().getType() : null;
        if (castExpression.getExpression() instanceof LambdaExpressionTree lambda
                && isFunctionalInterface(targetType)) {
            resetImplicitLambdaParameters(lambda);
            postResolve(lambda, targetType, scope);
        }
        return result;
    }

    @Override
    public Object visitWhileStatement(final WhileStatementTree whileStatement, final Scope scope) {
        super.visitWhileStatement(whileStatement, scope);
        return defaultAnswer(whileStatement, scope);
    }

    @Override
    public Object visitDoWhileStatement(final DoWhileStatementTree doWhileStatement, final Scope scope) {
        super.visitDoWhileStatement(doWhileStatement, scope);
        return defaultAnswer(doWhileStatement, scope);
    }

    /**
     * Binaire numerieke promotie (JLS 5.6.2): na unboxing double, float, long
     * of anders int. Zonder dit kreeg {@code c + 1} (char + int) het type char
     * en koos println de char-overload; {@code int * long} werd int. Twee
     * booleans (bij &amp;, | en ^) blijven boolean. Null als een kant geen
     * (geboxte) primitieve is.
     */
    private TypeMirror binaryNumericPromotion(final TypeMirror leftType, final TypeMirror rightType) {
        final TypeMirror left = unboxedPrimitive(leftType);
        final TypeMirror right = unboxedPrimitive(rightType);
        if (left == null || right == null) {
            return null;
        }
        final TypeKind l = left.getKind();
        final TypeKind r = right.getKind();
        if (l == TypeKind.BOOLEAN || r == TypeKind.BOOLEAN) {
            return l == r ? left : null;
        }
        if (l == TypeKind.DOUBLE || r == TypeKind.DOUBLE) {
            return types.getPrimitiveType(TypeKind.DOUBLE);
        }
        if (l == TypeKind.FLOAT || r == TypeKind.FLOAT) {
            return types.getPrimitiveType(TypeKind.FLOAT);
        }
        if (l == TypeKind.LONG || r == TypeKind.LONG) {
            return types.getPrimitiveType(TypeKind.LONG);
        }
        return types.getPrimitiveType(TypeKind.INT);
    }

    /** Unaire numerieke promotie (JLS 5.6.1): byte/short/char worden int. */
    private TypeMirror unaryNumericPromotion(final TypeMirror type) {
        final TypeMirror primitive = unboxedPrimitive(type);
        if (primitive == null) {
            return null;
        }
        final TypeKind kind = primitive.getKind();
        return kind == TypeKind.BYTE || kind == TypeKind.SHORT || kind == TypeKind.CHAR
                ? types.getPrimitiveType(TypeKind.INT) : primitive;
    }

    private TypeMirror unboxedPrimitive(final TypeMirror type) {
        if (type == null) {
            return null;
        }
        if (type.isPrimitiveType()) {
            return type;
        }
        return types.isBoxType(type) ? types.unboxedType(type) : null;
    }

    private BinaryExpressionTree transformBinaryExpression(final BinaryExpressionTree binaryExpression,
                                                           final TypeMirror leftType,
                                                           final TypeMirror rightType) {
        if (leftType instanceof PrimitiveType primitiveType) {
            if (rightType instanceof PrimitiveType rightPrimitiveType) {
                return transformBinaryExpression(
                        binaryExpression,
                        primitiveType,
                        rightPrimitiveType
                );
            } else {
                return binaryExpression;
            }
        }

        return binaryExpression;
    }

    private BinaryExpressionTree transformBinaryExpression(final BinaryExpressionTree binaryExpression,
                                                           final PrimitiveType leftType,
                                                           final PrimitiveType rightType) {
        if (leftType.getKind() == TypeKind.BYTE) {
            return binaryExpression;
        } else if (leftType.getKind() == TypeKind.LONG) {
            if (rightType.getKind() == TypeKind.INT
                    && binaryExpression.getRight() instanceof LiteralExpressionTree rightLiteral
                    && rightLiteral.getLiteral() instanceof Integer literal) {

                rightLiteral.setLiteral(literal.longValue());
                rightLiteral.setLiteralKind(LiteralExpressionTree.Kind.LONG);
                rightLiteral.setType(types.getPrimitiveType(TypeKind.LONG));

                return binaryExpression;
            }
        }

        return binaryExpression;
    }

    @Override
    public Object visitAnnotation(final AnnotationTree annotationTree, final Scope scope) {
        acceptTree(annotationTree.getName(), scope);
        var annotationType = (DeclaredType) annotationTree.getName().getType();

        if (annotationType == null) {
            annotationType = compilerContext.getTypes()
                    .getErrorType(annotationTree.getName().getName());
            annotationTree.getName().setType(annotationType);
        }

        final var annotationScope = new SymbolScope(annotationType, scope);

        final var values = annotationTree.getArguments().stream()
                .map(it -> (Pair<ExecutableElement, AnnotationValue>) acceptTree(it, annotationScope))
                .filter(it -> it.first() != null && it.second() != null)
                .collect(Collectors.toMap(
                        Pair::first,
                        Pair::second,
                        (first, second) -> {
                            throw new IllegalStateException("an annotation element is given twice");
                        },
                        LinkedHashMap::new));

        return AnnotationBuilder.createAnnotation(
                annotationType,
                values
        );
    }

    @Override
    public Object visitPrimitiveType(final PrimitiveTypeTree primitiveType,
                                     final Scope scope) {
        final var type = switch (primitiveType.getKind()) {
            case BOOLEAN -> types.getPrimitiveType(TypeKind.BOOLEAN);
            case CHAR -> types.getPrimitiveType(TypeKind.CHAR);
            case BYTE -> types.getPrimitiveType(TypeKind.BYTE);
            case SHORT -> types.getPrimitiveType(TypeKind.SHORT);
            case INT -> types.getPrimitiveType(TypeKind.INT);
            case FLOAT -> types.getPrimitiveType(TypeKind.FLOAT);
            case LONG -> types.getPrimitiveType(TypeKind.LONG);
            case DOUBLE -> types.getPrimitiveType(TypeKind.DOUBLE);
            case VOID -> types.getNoType(TypeKind.VOID);
        };

        primitiveType.setType(type);
        return defaultAnswer(primitiveType, scope);
    }

    @Override
    public Object visitSwitchStatement(final SwitchStatement switchStatement, final Scope scope) {
        acceptTree(switchStatement.getSelector(), scope);
        // Zonder symbool (bv. `column.overflow`, een veldtoegang) het statische
        // type van de selector: anders vonden enum-labels als `case WRAP:`
        // hun constante niet.
        Element selectorElement = switchStatement.getSelector().getSymbol();
        if (selectorElement == null && switchStatement.getSelector().getType() != null
                && switchStatement.getSelector().getType().asElement() instanceof TypeElement selectorType) {
            selectorElement = selectorType;
        }
        final var switchScope = new SwitchScope(
                selectorElement,
                scope
        );
        switchStatement.getCases().forEach(caseStatement -> acceptTree(caseStatement, switchScope));
        return defaultAnswer(switchStatement, switchScope);
    }

    @Override
    public Object visitSwitchExpression(final SwitchExpressionTree switchExpression, final Scope scope) {
        acceptTree(switchExpression.getSelector(), scope);
        Element selectorElement = switchExpression.getSelector().getSymbol();
        if (selectorElement == null && switchExpression.getSelector().getType() != null
                && switchExpression.getSelector().getType().asElement() instanceof TypeElement selectorType) {
            selectorElement = selectorType;
        }
        final var switchScope = new SwitchScope(
                selectorElement,
                scope
        );
        switchExpression.getCases().forEach(caseStatement -> acceptTree(caseStatement, switchScope));

        // De switch-expressie evalueert tot het resultaat: het type van de
        // eerst beschikbare waarde (een regel-expr of een yield).
        final var type = switchExpressionType(switchExpression);
        if (type != null) {
            switchExpression.setType(type);
        }
        return defaultAnswer(switchExpression, switchScope);
    }

    private TypeMirror switchExpressionType(final SwitchExpressionTree switchExpression) {
        for (final var caseStatement : switchExpression.getCases()) {
            final var body = caseStatement.getBody();
            if (body instanceof ExpressionTree expressionTree) {
                final var type = expressionTree.getType();
                if (type != null) {
                    return type;
                }
            } else if (body instanceof BlockStatementTree blockStatement) {
                final var yieldType = firstYieldType(blockStatement);
                if (yieldType != null) {
                    return yieldType;
                }
            }
        }
        return null;
    }

    private TypeMirror firstYieldType(final BlockStatementTree blockStatement) {
        for (final var statement : blockStatement.getStatements()) {
            if (statement instanceof YieldStatement yieldStatement) {
                final var expression = yieldStatement.getExpression();
                if (expression != null && expression.getType() != null) {
                    return expression.getType();
                }
            } else if (statement instanceof BlockStatementTree nested) {
                final var yieldType = firstYieldType(nested);
                if (yieldType != null) {
                    return yieldType;
                }
            }
        }
        return null;
    }

    @Override
    public Object visitEnhancedForStatement(final EnhancedForStatementTree enhancedForStatement, final Scope scope) {
        acceptTree(enhancedForStatement.getExpression(), scope);

        if (enhancedForStatement.getLocalVariable().getVariableType() instanceof VariableTypeTree variableTypeTree) {
            final DeclaredType expressionType;

            final var expression = enhancedForStatement.getExpression();
            final var symbol = expression.getSymbol();

            if (symbol != null) {
                expressionType = asDeclaredType(symbol.asType());
            } else {
                expressionType = asDeclaredType(expression.getType());
            }

            final var type = expressionType.getTypeArguments().getFirst();
            variableTypeTree.setType(type);
        }

        acceptTree(enhancedForStatement.getLocalVariable(), scope);
        acceptTree(enhancedForStatement.getStatement(), scope);
        return defaultAnswer(enhancedForStatement, scope);
    }

    @Override
    public Object visitTypeParameter(final TypeParameterTree typeParameterTree,
                                     final Scope scope) {
        final var currentClass = scope.getCurrentClass();

        var typeBound = typeParameterTree.getTypeBound().stream()
                .map(it -> resolveBoundType(it, scope))
                .filter(Objects::nonNull)
                .toList();

        final var upperBound = switch (typeBound.size()) {
            case 0 -> loader.loadClass(
                    findModuleElement(currentClass),
                    Constants.OBJECT
            ).asType();
            case 1 -> typeBound.getFirst();
            default -> types.getIntersectionType(typeBound);
        };

        return types.getTypeVariable(
                typeParameterTree.getIdentifier().getName(),
                upperBound,
                null
        ).asElement();
    }

    private boolean isErrorType(final TypeMirror type) {
        if (type == null) {
            return false;
        }
        try {
            return type.isError();
        } catch (final NullPointerException e) {
            // Sommige synthetische types hebben geen element.
            return false;
        }
    }

    private DeclaredType asDeclaredType(final TypeMirror typeMirror) {
        if (typeMirror instanceof DeclaredType declaredType) {
            return declaredType;
        } else if (typeMirror instanceof VariableType variableType) {
            return (DeclaredType) variableType.getInterferedType();
        } else {
            return null;
        }
    }

    private ModuleElement findModuleElement(final Element element) {
        if (element == null) {
            return null;
        }
        if (element instanceof PackageElement packageElement) {
            return packageElement.getModuleSymbol();
        } else {
            return findModuleElement(element.getEnclosingElement());
        }
    }

    @Override
    public Object visitFieldAccessExpression(final FieldAccessExpressionTree fieldAccessExpression,
                                             final Scope scope) {
        if (resolveQualifiedClassName(fieldAccessExpression, scope)) {
            return defaultAnswer(fieldAccessExpression, scope);
        }

        final var selected = fieldAccessExpression.getSelected();
        acceptTree(selected, scope);

        final var varElement = TreeUtils.getSymbol(selected);

        if ("length".equals(fieldAccessExpression.getField().getName())) {
            final var selectedRetType = selected.getType() != null
                    ? selected.getType()
                    : (selected instanceof MethodInvocationTree selectedInvocation
                    && selectedInvocation.getMethodType() != null
                    ? selectedInvocation.getMethodType().getReturnType()
                    : compilerContext.getTreeUtils().typeOf(selected));
            final var selectedVarType = selectedRetType != null
                    ? selectedRetType
                    : (varElement != null ? varElement.asType() : null);

            // Alleen een array heeft een length-lengte; `values[0][3].length`
            // met Text[][] values is het veld `length` van Text.
            if (selectedVarType instanceof ArrayType
                    || (selected instanceof ArrayAccessExpressionTree
                    && arrayAccessLeafType((ArrayAccessExpressionTree) selected) instanceof ArrayType)) {
                final var intType = types.getPrimitiveType(TypeKind.INT);
                fieldAccessExpression.getField().setType(intType);
                // `length` van een array is geen veld: een eerder gevonden
                // symbool (bv. een ErrorSymbol uit een pass zonder type)
                // zou als instantieveld worden behandeld.
                fieldAccessExpression.getField().setSymbol(null);
                fieldAccessExpression.setType(intType);
                return defaultAnswer(fieldAccessExpression, scope);
            }
        }

        var selectedType = selected.getType();

        if (selectedType == null && varElement != null) {
            selectedType = varElement.asType();
        }

        if (selectedType != null && "class".equals(fieldAccessExpression.getField().getName())
                && (selectedType instanceof ArrayType || asDeclaredType(selectedType) != null || selectedType.isPrimitiveType())) {
            TypeMirror classTypeArg = selectedType;
            if (!(selectedType instanceof ArrayType)
                    && !(selectedType instanceof DeclaredType)
                    && selectedType.isPrimitiveType()) {
                final var boxedName = boxedClassName(selectedType.getKind());
                if (boxedName != null) {
                    final var boxedClass = loader.loadClass(scope.findModuleElement(), boxedName);
                    if (boxedClass != null) {
                        classTypeArg = boxedClass.asType();
                    }
                }
            }
            final var classLiteralType = types.getDeclaredType(
                    loader.loadClass(scope.findModuleElement(), Constants.CLAZZ),
                    classTypeArg
            );
            fieldAccessExpression.getField().setType(classLiteralType);
            fieldAccessExpression.setType(classLiteralType);
            return defaultAnswer(fieldAccessExpression, scope);
        }

        final DeclaredType declaredType = selectedType != null
                ? asDeclaredType(selectedType)
                : null;

        if (declaredType != null) {
            final var symbolScope = new SymbolScope(
                    declaredType,
                    scope.getGlobalScope()
            );
            acceptTree(fieldAccessExpression.getField(), symbolScope);
        }

        final var fieldSymbol = fieldAccessExpression.getField().getSymbol();

        if ((fieldSymbol == null || fieldSymbol instanceof ErrorSymbol)
                && selectedType instanceof DeclaredType selectedDeclaredType) {
            final var selectedClassName = selectedDeclaredType.asTypeElement().getQualifiedName();
            final var nestedClass = loader.loadClass(
                    scope.findModuleElement(),
                    selectedClassName + "$" + fieldAccessExpression.getField().getName()
            );

            if (nestedClass != null
                    && !(nestedClass instanceof io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ErrorSymbol)
                    && nestedClass instanceof io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol nestedClassSymbol
                    && (nestedClassSymbol.getClassFile() != null || nestedClassSymbol.getSourceFile() != null)
                    && (nestedClass.getKind().isClass() || nestedClass.getKind().isInterface())) {
                fieldAccessExpression.getField().setSymbol(nestedClass);
                fieldAccessExpression.setType(nestedClass.asType());
                return defaultAnswer(fieldAccessExpression, scope);
            }
        }

        if (fieldAccessExpression.getField().getType() == null
                && fieldSymbol instanceof ClassSymbol fieldClassSymbol) {
            fieldAccessExpression.getField().setType(fieldClassSymbol.asType());
        }

        fieldAccessExpression.setType(fieldAccessExpression.getField().getType());
        return defaultAnswer(fieldAccessExpression, scope);
    }

    /**
     * Een volledig gekwalificeerde klassenaam als expressie, zoals
     * {@code java.text.BreakIterator} in {@code java.text.BreakIterator.DONE}
     * (JLS 6.5.2). De wortel {@code java} is geen variabele of type, dus werd
     * elke naam in de keten als onbekend symbool gemeld. Als de wortel niet
     * resolveert en de hele keten een (eventueel geneste) klasse aanduidt,
     * krijgen de pakketdelen een pakketsymbool en de klassedelen hun type.
     * Een keten die eindigt op een veld of methode valt hier buiten: de
     * aanroeper resolveert dan eerst de kortere keten (de klasse) zelf.
     */
    private boolean resolveQualifiedClassName(final FieldAccessExpressionTree fieldAccess,
                                              final Scope scope) {
        final List<IdentifierTree> parts = new java.util.ArrayList<>();
        if (!collectNameChain(fieldAccess, parts)) {
            return false;
        }
        final var root = parts.getFirst();
        if (root.getSymbol() != null && !(root.getSymbol() instanceof ErrorSymbol)) {
            return false;
        }
        if (scope.resolve(root.getName()) != null || resolveType(root.getName(), scope) != null) {
            return false;
        }
        final var module = scope.findModuleElement();
        for (int classIndex = 1; classIndex < parts.size(); classIndex++) {
            final var packageName = parts.subList(0, classIndex).stream()
                    .map(IdentifierTree::getName)
                    .collect(Collectors.joining("."));
            String binaryName = packageName + "." + parts.get(classIndex).getName();
            final List<TypeMirror> classTypes = new java.util.ArrayList<>();
            TypeElement current = loadExistingClass(module, binaryName);
            if (current == null) {
                continue;
            }
            classTypes.add(current.asType());
            for (int i = classIndex + 1; i < parts.size() && current != null; i++) {
                binaryName = binaryName + "$" + parts.get(i).getName();
                current = loadExistingClass(module, binaryName);
                if (current != null) {
                    classTypes.add(current.asType());
                }
            }
            if (current == null) {
                return false;
            }
            final var symbolTable = compilerContext.getSymbolTable();
            for (int i = 0; i < classIndex; i++) {
                final var name = parts.subList(0, i + 1).stream()
                        .map(IdentifierTree::getName)
                        .collect(Collectors.joining("."));
                final var packageSymbol = symbolTable.lookupPackage(module, name);
                parts.get(i).setSymbol(packageSymbol);
                parts.get(i).setType(packageSymbol.asType());
            }
            for (int i = classIndex; i < parts.size(); i++) {
                parts.get(i).setSymbol(null);
                parts.get(i).setType(classTypes.get(i - classIndex));
            }
            setChainTypes(fieldAccess, parts);
            return true;
        }
        return false;
    }

    /** Verzamelt de identifiers van een keten {@code a.b.c}; false bij iets anders dan namen. */
    private static boolean collectNameChain(final ExpressionTree expression, final List<IdentifierTree> parts) {
        if (expression instanceof FieldAccessExpressionTree fieldAccess) {
            if (!collectNameChain(fieldAccess.getSelected(), parts)) {
                return false;
            }
            parts.add(fieldAccess.getField());
            return true;
        }
        if (expression instanceof IdentifierTree identifier) {
            parts.add(identifier);
            return true;
        }
        return false;
    }

    /** Elk tussenknooppunt van de keten krijgt het type van zijn laatste naam. */
    private static void setChainTypes(final ExpressionTree expression, final List<IdentifierTree> parts) {
        if (expression instanceof FieldAccessExpressionTree fieldAccess) {
            setChainTypes(fieldAccess.getSelected(), parts);
            fieldAccess.setType(fieldAccess.getField().getType());
        }
    }

    /** Een klasse die echt bestaat (class- of bronbestand), anders null. */
    private TypeElement loadExistingClass(final ModuleElement module, final String binaryName) {
        final var element = loader.loadClass(module, binaryName);
        if (element instanceof ClassSymbol classSymbol
                && !(element instanceof ErrorSymbol)
                && (classSymbol.getClassFile() != null || classSymbol.getSourceFile() != null)) {
            return classSymbol;
        }
        return null;
    }

    @Override
    public Object visitIdentifier(final IdentifierTree identifier,
                                  final Scope scope) {
        var type = identifier.getType();

        if (isErrorType(type)) {
            // Een fouttype van een eerdere (ongebonden) passe mag een
            // properde hersolutering in een latere pas niet blokkeren.
            type = null;
        }

        if (type == null
                && identifier.getSymbol() == null
                && (Constants.THIS.equals(identifier.getName())
                || Constants.SUPER.equals(identifier.getName()))) {
            final var currentClass = scope.getCurrentClass();

            if (currentClass != null) {
                if (Constants.SUPER.equals(identifier.getName())
                        && currentClass.getSuperclass() instanceof DeclaredType superDeclaredType) {
                    type = superDeclaredType;
                } else if (currentClass.asType() instanceof DeclaredType currentDeclaredType) {
                    type = currentDeclaredType;
                }
            }
        }

        if (type == null) {
            type = resolveType(identifier.getName(), scope);
        }

        // Een identifier die een TYPE aanduidt (geen waarde) krijgt alleen
        // een type en geen symbool. Zodra er echter al een symbool aanwezig
        // is, is het een waarde-referentie: het symbool moet dan behouden
        // blijven en (opnieuw) geresolveerd worden. Anders wist een tweede
        // resolutie-pas het symbool van veld-referenties, omdat het type dan
        // immers al gezet is door de eerste pas.
        if (type != null && identifier.getSymbol() == null) {
            identifier.setType(type);
            identifier.setSymbol(null);
            return defaultAnswer(identifier, scope);
        }

        var symbol = scope.resolve(identifier.getName());

        if (symbol == null) {
            symbol = resolveAfterEnclosingCompletion(identifier.getName(), scope);
        }

        if (symbol != null) {
            identifier.setSymbol(symbol);
            // Also replace an error/unknown type from an earlier pass: an
            // implicit lambda parameter in the body (`(a, b) -> Math.max(a, b)`)
            // kept the unknown type of the first pass, and the call did
            // not resolve once the parameters were typed.
            if ((identifier.getType() == null || isErrorType(identifier.getType()))
                    && symbol.asType() != null) {
                identifier.setType(symbol.asType());
            }
        } else if (identifier.getSymbol() == null) {
            identifier.setSymbol(
                    compilerContext.getElementBuilders()
                            .createErrorSymbol(identifier.getName())
            );
            identifier.setType(types.getErrorType(identifier.getName()));
        }

        return defaultAnswer(identifier, scope);
    }


    @Override
    public Object visitReturnStatement(final ReturnStatementTree returnStatement,
                                       final Scope scope) {
        final var expression = returnStatement.getExpression();

        final TypeMirror returnType = currentReturnType(scope);

        if (returnType != null) {
            for (final var lambdaExpression : targetTypedLambdas(expression)) {
                lambdaExpression.setType(returnType);
                lambdaCheck(lambdaExpression, returnType);
            }
        }

        if (expression instanceof MemberReference memberReference && returnType != null
                && returnStatement instanceof io.github.potjerodekool.nabu.tree.statement.impl.CReturnStatementTree returnTree) {
            final var type = returnType;
            acceptTree(memberReference, scope);
            final var lambda = memberReferenceToLambda(memberReference, type);
            if (lambda != null) {
                returnTree.expression(lambda);
                lambda.setType(type);
                lambdaCheck(lambda, type);
            } else {
                memberReference.setType(type);
            }
        }

        return super.visitReturnStatement(returnStatement, scope);
    }

    @Override
    public Object visitNewClass(final NewClassExpression newClassExpression, final Scope scope) {
        acceptTree(newClassExpression.getName(), scope);
        newClassExpression.getArguments().forEach(argument -> acceptTree(argument, scope));

        if (newClassExpression.getType() == null
                && newClassExpression.getName() != null
                && newClassExpression.getName().getType() != null) {
            newClassExpression.setType(newClassExpression.getName().getType());
        }

        resolveLambdaArgumentsOfConstructor(newClassExpression, scope);

        final var classDeclaration = newClassExpression.getClassDeclaration();

        if (classDeclaration != null) {
            if (classDeclaration.getClassSymbol() instanceof ClassSymbol anonymousClass
                    && anonymousClass.getCompleter() != null
                    && anonymousClass.getCompleter() != Completer.NULL_COMPLETER) {
                anonymousClass.complete();
            }
            // JLS §15.9.5: een anonieme klasse breidt het genoemde type uit,
            // of implementeert het (en breidt Object uit) als het een
            // interface is. Zonder dit stond er Object zonder interfaces, en
            // zag de codegen de anonieme klasse niet als implementatie.
            if (classDeclaration.getClassSymbol() instanceof ClassSymbol anonymousClass
                    && newClassExpression.getType() instanceof DeclaredType namedType
                    && namedType.asTypeElement() != null) {
                if (namedType.asTypeElement().getKind().isInterface()) {
                    anonymousClass.setSuperClass(compilerContext.getTypes().getObjectType());
                    anonymousClass.setInterfaces(List.of(namedType));
                } else {
                    anonymousClass.setSuperClass(namedType);
                }
            }

            acceptTree(classDeclaration, scope);
        }

        return newClassExpression;
    }

    /**
     * A lambda or method reference in the arguments of {@code new Thread(() -> ...)} gets the type of the
     * parameter of the constructor that is called, as the arguments of a method call do.
     */
    private void resolveLambdaArgumentsOfConstructor(final NewClassExpression newClassExpression,
                                                     final Scope scope) {
        final var arguments = newClassExpression.getArguments();
        if (arguments.stream().noneMatch(argument -> argument instanceof LambdaExpressionTree
                || argument instanceof MemberReference)
                || !(newClassExpression.getType() instanceof DeclaredType constructed)) {
            return;
        }
        final var constructor = methodResolver.resolveConstructor(constructed, arguments);
        if (constructor.isEmpty()) {
            return;
        }
        final var parameterTypes = constructor.get().getParameterTypes();
        for (var i = 0; i < arguments.size() && i < parameterTypes.size(); i++) {
            final var parameterType = parameterTypes.get(i);
            if (arguments.get(i) instanceof LambdaExpressionTree lambdaExpression) {
                lambdaCheck(lambdaExpression, parameterType);
                postResolve(lambdaExpression, parameterType, scope);
            } else if (arguments.get(i) instanceof MemberReference memberReference) {
                final var lambda = memberReferenceToLambda(memberReference, parameterType);
                if (lambda != null) {
                    arguments.set(i, lambda);
                    postResolve(lambda, parameterType, scope);
                }
            }
        }
    }

    @Override
    public Object visitMethodInvocation(final MethodInvocationTree methodInvocation,
                                        final Scope scope) {
        final var methodSelector = methodInvocation.getMethodSelector();
        acceptTree(methodSelector, scope);

        methodInvocation.getArguments().forEach(arg -> {
            acceptTree(arg, scope);
        });
        methodInvocation.getTypeArguments().forEach(typeArgument ->
                acceptTree(typeArgument, scope));

        // @ExtensionMethod with suppressBaseMethods = true (the default): the extension method wins over a method of the type itself
        var resolvedMethodTypeOptional = extensionMethod(methodInvocation, scope, true);
        if (resolvedMethodTypeOptional.isEmpty()) {
            resolvedMethodTypeOptional = methodResolver.resolveMethod(methodInvocation, scope);
        }
        if (resolvedMethodTypeOptional.isEmpty()) {
            resolvedMethodTypeOptional = extensionMethod(methodInvocation, scope, false);
        }

        resolvedMethodTypeOptional.ifPresent(resolvedMethodType -> {
            methodSelector.setType(resolvedMethodType.getOwner().asType());
            methodInvocation.setMethodType(resolvedMethodType);
            final var boxer = compilerContext.getArgumentBoxer();
            boxer.boxArguments(methodInvocation);
        });

        if (resolvedMethodTypeOptional.isPresent()) {
            final var arguments = methodInvocation.getArguments();
            final var parameterTypes = methodInvocation.getMethodType().getParameterTypes();

            for (var i = 0; i < arguments.size(); i++) {
                if (i >= parameterTypes.size()) {
                    break;
                }
                final var argument = arguments.get(i);
                final var parameterType = parameterTypes.get(i);

                if (argument instanceof MemberReference memberReference) {
                    final var lambda = memberReferenceToLambda(memberReference, parameterType);
                    if (lambda != null) {
                        arguments.set(i, lambda);
                        postResolve(lambda, parameterType, scope);
                    }
                } else {
                    // A lambda, or the lambdas that are the branches of a conditional expression.
                    for (final var lambdaExpression : targetTypedLambdas(argument)) {
                        lambdaCheck(lambdaExpression, parameterType);
                        postResolve(lambdaExpression, parameterType, scope);
                    }
                }
            }
        }

        return null;
    }

    /**
     * {@code @ExtensionMethod} (Lombok): {@code x.m(args)} where the type of {@code x} has no such method is
     * {@code Ext.m(x, args)} for a static method of one of the classes of the annotation on the current class or the
     * classes around it. The tree is changed in place when a method is found.
     */
    private Optional<ExecutableType> extensionMethod(final MethodInvocationTree methodInvocation,
                                                     final Scope scope,
                                                     final boolean onlySuppressing) {
        if (!(methodInvocation.getMethodSelector() instanceof FieldAccessExpressionTree access)
                || !(methodInvocation instanceof io.github.potjerodekool.nabu.tree.expression.impl.CMethodInvocationTree invocation)) {
            return Optional.empty();
        }
        Element current = scope.getCurrentClass();
        while (current != null) {
            if (current instanceof TypeElement type) {
                for (final var extension : extensionClasses(type, onlySuppressing)) {
                    final var name = access.getField().getName();
                    final boolean hasMethod = ElementFilter.methodsIn(extension.getEnclosedElements()).stream()
                            .anyMatch(method -> name.equals(method.getSimpleName()) && method.isStatic());
                    if (!hasMethod) {
                        continue;
                    }
                    final var receiver = access.getSelected();
                    final var saved = new ArrayList<>(invocation.getArguments());
                    final var arguments = new ArrayList<ExpressionTree>();
                    arguments.add(receiver);
                    arguments.addAll(saved);
                    invocation.setArguments(arguments);
                    final var owner = extension.asType().accept(new io.github.potjerodekool.nabu.compiler.frontend.desugar.lambda.TypeExpressionCreator(), null);
                    owner.setType(extension.asType());
                    access.selected(owner);
                    final var resolved = methodResolver.resolveMethod(invocation, scope);
                    if (resolved.isPresent()) {
                        return resolved;
                    }
                    invocation.setArguments(saved);
                    access.selected(receiver);
                }
            }
            current = current.getEnclosingElement();
        }
        return Optional.empty();
    }

    private static List<TypeElement> extensionClasses(final TypeElement type, final boolean onlySuppressing) {
        final var result = new ArrayList<TypeElement>();
        for (final var mirror : type.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().asTypeElement() == null
                    || !"lombok.experimental.ExtensionMethod".equals(mirror.getAnnotationType().asTypeElement().getQualifiedName())) {
                continue;
            }
            final boolean suppressing = mirror.getElementValues().entrySet().stream()
                    .noneMatch(entry -> "suppressBaseMethods".equals(entry.getKey().getSimpleName())
                            && Boolean.FALSE.equals(entry.getValue().getValue()));
            if (onlySuppressing && !suppressing) {
                continue;
            }
            for (final var entry : mirror.getElementValues().entrySet()) {
                if (!"value".equals(entry.getKey().getSimpleName())) {
                    continue;
                }
                final Object value = entry.getValue().getValue();
                final var values = value instanceof List<?> list ? list : List.of(value);
                for (final var item : values) {
                    final Object inner = item instanceof AnnotationValue annotationValue ? annotationValue.getValue() : item;
                    if (inner instanceof io.github.potjerodekool.nabu.type.DeclaredType declared && declared.asTypeElement() != null) {
                        result.add(declared.asTypeElement());
                    }
                }
            }
        }
        return result;
    }

    /**
     * A method reference (JLS 15.13) as the equivalent lambda for its target
     * type, which the lambda pipeline then compiles:
     * {@code Type::staticM} becomes {@code (a..) -> Type.staticM(a..)},
     * {@code Type::instM} becomes {@code (r, a..) -> r.instM(a..)} (unbound
     * receiver), {@code expr::m} becomes {@code (a..) -> expr.m(a..)} and
     * {@code Type::new} becomes {@code (a..) -> new Type(a..)}. Unlike the JLS,
     * the receiver expression of a bound reference is evaluated at each call.
     * Null if the target is not a functional interface.
     */
    private static final String REF_PARAMETER = "ref__";

    /** Name of the captured receiver of a bound method reference (+ a number). */
    private static final String REF_RECEIVER = "ref__receiver";

    /** Global, so names are unique in a method even across resolver instances. */
    private static final java.util.concurrent.atomic.AtomicInteger BOUND_RECEIVER_COUNT =
            new java.util.concurrent.atomic.AtomicInteger();

    private static boolean isThisOrSuper(final ExpressionTree tree) {
        return tree instanceof IdentifierTree identifier
                && (Constants.THIS.equals(identifier.getName()) || Constants.SUPER.equals(identifier.getName()));
    }

    /**
     * Makes the captured receiver of a lambda made from a bound method
     * reference visible to its body, with the receiver expression's type.
     */
    /**
     * The return types of the lambda bodies being resolved, innermost first
     * (empty if unknown, as in a first pass): a `return` in a block lambda
     * targets the lambda's SAM, not the enclosing method, which a lambda body
     * does not have (`() -> { return () -> 7; }` crashed).
     */
    private final java.util.ArrayDeque<java.util.Optional<TypeMirror>> lambdaReturnTypes = new java.util.ArrayDeque<>();

    private void acceptLambdaBody(final LambdaExpressionTree lambda, final Scope scope, final TypeMirror returnType) {
        lambdaReturnTypes.push(java.util.Optional.ofNullable(returnType));
        try {
            acceptTree(lambda.getBody(), scope);
        } finally {
            lambdaReturnTypes.pop();
        }
    }

    /** The type a `return` here returns: the innermost lambda's, else the method's; null if unknown. */
    private TypeMirror currentReturnType(final Scope scope) {
        if (!lambdaReturnTypes.isEmpty()) {
            return lambdaReturnTypes.peek().orElse(null);
        }
        final var method = scope.getCurrentMethod();
        return method != null ? method.getReturnType() : null;
    }

    private void defineBoundReceiver(final LambdaExpressionTree lambda, final Scope scope) {
        if (lambda.getBoundReceiverName() == null) {
            return;
        }
        TypeMirror type = compilerContext.getTreeUtils().typeOf(lambda.getBoundReceiver());
        if (type == null) {
            type = types.getUnknownType();
        }
        scope.define(new VariableSymbolBuilderImpl()
                .kind(ElementKind.PARAMETER)
                .simpleName(lambda.getBoundReceiverName())
                .type(type)
                .build());
    }

    private LambdaExpressionTree memberReferenceToLambda(final MemberReference memberReference,
                                                         final TypeMirror targetType) {
        if (!(targetType instanceof DeclaredType) || targetType.asTypeElement() == null
                || !targetType.asTypeElement().isFunctionalInterface()) {
            return null;
        }
        final var sam = targetType.asTypeElement().findFunctionalMethod();
        if (sam == null) {
            return null;
        }
        final int arity = sam.getParameters().size();
        final int line = memberReference.getLineNumber();
        final int column = memberReference.getColumnNumber();
        final List<Tree> parameters = new ArrayList<>();
        final List<ExpressionTree> arguments = new ArrayList<>();
        // Implicit parameters in the parser's form (a declarator without a
        // type); the names cannot clash with Java identifiers in the body
        // because the body only refers to the parameters and the qualifier.
        for (int i = 0; i < arity; i++) {
            parameters.add(io.github.potjerodekool.nabu.compiler.lang.support.shared.CompilerVisitorHelper
                    .toLambdaVariable(TreeMaker.identifier(REF_PARAMETER + i, line, column)));
            arguments.add(TreeMaker.identifier(REF_PARAMETER + i, line, column));
        }
        final var qualifier = memberReference.getExpression();
        final ExpressionTree body;
        if (memberReference.getMode() == MemberReference.ReferenceKind.NEW) {
            body = TreeMaker.newClassExpression(qualifier, List.of(), arguments, null, line, column);
        } else {
            final String name = memberReference.getName();
            final TypeElement qualifierType = qualifierTypeElement(qualifier);
            final boolean unboundReceiver = qualifierType != null && arity > 0
                    && !hasMethod(qualifierType, name, arity, true)
                    && hasMethod(qualifierType, name, arity - 1, false);
            final ExpressionTree selector;
            final List<ExpressionTree> callArguments;
            String boundReceiverName = null;
            if (unboundReceiver) {
                selector = TreeMaker.fieldAccessExpressionTree(TreeMaker.identifier(REF_PARAMETER + 0, line, column),
                        TreeMaker.identifier(name, line, column), line, column);
                callArguments = new ArrayList<>(arguments.subList(1, arguments.size()));
            } else if (qualifierType == null && !isThisOrSuper(qualifier)) {
                // `expr::m` (JLS 15.13.3): expr is evaluated once, when the
                // reference is created, and captured; the body calls m on
                // the captured value.
                boundReceiverName = REF_RECEIVER + BOUND_RECEIVER_COUNT.getAndIncrement();
                selector = TreeMaker.fieldAccessExpressionTree(
                        TreeMaker.identifier(boundReceiverName, line, column),
                        TreeMaker.identifier(name, line, column), line, column);
                callArguments = arguments;
            } else {
                selector = TreeMaker.fieldAccessExpressionTree(qualifier,
                        TreeMaker.identifier(name, line, column), line, column);
                callArguments = arguments;
            }
            body = TreeMaker.methodInvocationTree(selector, memberReference.getTypeArguments(),
                    callArguments, line, column);
            if (boundReceiverName != null) {
                final var lambda = TreeMaker.lambdaExpressionTree(parameters, body, line, column);
                lambda.setBoundReceiver(qualifier, boundReceiverName);
                return lambda;
            }
        }
        return TreeMaker.lambdaExpressionTree(parameters, body, line, column);
    }

    /** The type a method-reference qualifier names, or null if it is an expression. */
    private static TypeElement qualifierTypeElement(final ExpressionTree qualifier) {
        if (qualifier instanceof IdentifierTree || qualifier instanceof FieldAccessExpressionTree) {
            final var symbol = TreeUtils.getSymbol(qualifier);
            if (symbol instanceof TypeElement typeElement) {
                return typeElement;
            }
            if (symbol instanceof VariableElement || Constants.THIS.equals(qualifier.toString())
                    || Constants.SUPER.equals(qualifier.toString())) {
                return null;
            }
            // A type name whose identifier only carries the type (String::length).
            final var type = qualifier.getType();
            return type instanceof DeclaredType ? type.asTypeElement() : null;
        }
        // A parameterized or array type (List<String>::size); any other
        // expression (a call, `new X()`) is a receiver, not a type.
        if (qualifier instanceof TypeApplyTree || qualifier instanceof ArrayTypeTree) {
            final var type = qualifier.getType();
            return type != null ? type.asTypeElement() : null;
        }
        return null;
    }

    /** Whether the type or a supertype declares a method with this name and arity. */
    private static boolean hasMethod(final TypeElement type, final String name, final int arity,
                                     final boolean isStatic) {
        final var pending = new java.util.ArrayDeque<TypeElement>();
        final var seen = new java.util.HashSet<TypeElement>();
        pending.add(type);
        while (!pending.isEmpty()) {
            final var current = pending.poll();
            if (!seen.add(current)) {
                continue;
            }
            for (final var method : ElementFilter.methodsIn(current.getEnclosedElements())) {
                if (method.getSimpleName().equals(name) && method.getParameters().size() == arity
                        && method.isStatic() == isStatic) {
                    return true;
                }
            }
            if (current.getSuperclass() != null && current.getSuperclass().asTypeElement() != null) {
                pending.add(current.getSuperclass().asTypeElement());
            }
            for (final var itf : current.getInterfaces()) {
                if (itf.asTypeElement() != null) {
                    pending.add(itf.asTypeElement());
                }
            }
        }
        return false;
    }

    @Override
    public Object visitLiteralExpression(final LiteralExpressionTree literalExpression,
                                         final Scope scope) {
        final var loader = compilerContext.getClassElementLoader();
        final var types = compilerContext.getTypes();

        final TypeMirror type = switch (literalExpression.getLiteralKind()) {
            case INTEGER -> types.getPrimitiveType(TypeKind.INT);
            case LONG -> types.getPrimitiveType(TypeKind.LONG);
            case BOOLEAN -> types.getPrimitiveType(TypeKind.BOOLEAN);
            case STRING -> loader.loadClass(scope.findModuleElement(), Constants.STRING).asType();
            case NULL -> types.getNullType();
            case CLASS -> loader.loadClass(scope.findModuleElement(), Constants.CLAZZ).asType();
            case BYTE -> types.getPrimitiveType(TypeKind.BYTE);
            case SHORT -> types.getPrimitiveType(TypeKind.SHORT);
            case FLOAT -> types.getPrimitiveType(TypeKind.FLOAT);
            case DOUBLE -> types.getPrimitiveType(TypeKind.DOUBLE);
            case CHAR -> types.getPrimitiveType(TypeKind.CHAR);
        };

        literalExpression.setType(type);

        return null;
    }

    @Override
    public Object visitInstanceOfExpression(final InstanceOfExpression instanceOfExpression, final Scope scope) {
        acceptTree(instanceOfExpression.getExpression(), scope);

        final var typeExpression = instanceOfExpression.getTypeExpression();

        if (typeExpression instanceof TypePattern typePattern) {
            bindTypePattern(typePattern, scope);
        } else if (typeExpression instanceof RecordPattern recordPattern) {
            acceptTree(recordPattern, scope);
        } else {
            acceptTree(typeExpression, scope);
        }

        instanceOfExpression.setType(types.getPrimitiveType(TypeKind.BOOLEAN));
        return null;
    }

    @Override
    public Object visitTypePattern(final TypePattern typePattern, final Scope scope) {
        bindTypePattern(typePattern, scope);
        return defaultAnswer(typePattern, scope);
    }

    private void bindTypePattern(final TypePattern typePattern, final Scope scope) {
        final var variableDeclarator = typePattern.getVariableDeclarator();

        if (variableDeclarator == null) {
            return;
        }

        acceptTree(variableDeclarator.getVariableType(), scope);
        variableDeclarator.setType(variableDeclarator.getVariableType().getType());

        final var symbol = phaseUtils.createVariable(variableDeclarator);
        variableDeclarator.getName().setSymbol(symbol);
        scope.define(symbol);
    }

    @Override
    public Object visitRecordPattern(final RecordPattern recordPattern, final Scope scope) {
        acceptTree(recordPattern.getRecordType(), scope);
        recordPattern.getPatterns().forEach(pattern -> acceptTree(pattern, scope));
        return defaultAnswer(recordPattern, scope);
    }

    @Override
    public Object visitPatternCaseLabel(final PatternCaseLabel patternCaseLabel, final Scope scope) {
        acceptTree(patternCaseLabel.getPattern(), scope);

        final var guard = patternCaseLabel.getWhen();
        if (guard != null) {
            acceptTree(guard, scope);
        }

        return defaultAnswer(patternCaseLabel, scope);
    }

    @Override
    public Object visitArrayType(final ArrayTypeTree arrayTypeTree, final Scope scope) {
        acceptTree(arrayTypeTree.getComponentType(), scope);
        TypeMirror componentType = arrayTypeTree.getComponentType().getType();
        final var types = compilerContext.getTypes();
        // Elke dimensie voegt een array-type toe: `Text[][]` is
        // getArrayType(getArrayType(Text)). Eén keer wrappen verliest de
        // dimensie, waardoor de descriptor `[LText;` wordt i.p.v. `[[LText;`
        // en een AALOAD op een niet-array eindigt
        // ("Invalid stack frame value (must be an internal class name)").
        for (int i = 0; i < dimensionCount(arrayTypeTree); i++) {
            componentType = types.getArrayType(componentType);
        }
        arrayTypeTree.setType(componentType);
        return arrayTypeTree;
    }

    private static int dimensionCount(final ArrayTypeTree arrayTypeTree) {
        final var dimensions = arrayTypeTree.getDimensions();
        if (dimensions == null || dimensions.isEmpty()) {
            return 1;
        }
        return dimensions.size();
    }

    @Override
    public Object visitMemberReference(final MemberReference memberReference,
                                       final Scope scope) {
        final var expression = memberReference.getExpression();

        if (expression != null) {
            acceptTree(expression, scope);
        }

        final var expressionType = expression != null ? compilerContext.getTreeUtils().typeOf(expression) : null;
        final var methodName = memberReference.getName();

        if (expressionType instanceof DeclaredType declaredType) {
            final var typeElement = declaredType.asTypeElement();
            final var methods = ElementFilter.methodsIn(typeElement.getEnclosedElements())
                    .stream()
                    .filter(method -> method.getSimpleName().contentEquals(methodName))
                    .toList();

            if (!methods.isEmpty()) {
                final var method = methods.getFirst();
                final var executableType = (ExecutableType) types.asMemberOf(declaredType, method);
                memberReference.setType(executableType);
            } else {
                memberReference.setType(types.getErrorType(methodName));
            }
        } else if (expressionType != null) {
            memberReference.setType(expressionType);
        } else {
            memberReference.setType(types.getErrorType(methodName));
        }

        return defaultAnswer(memberReference, scope);
    }

    @Override
    public Object visitConstantCaseLabel(final ConstantCaseLabel constantCaseLabel, final Scope scope) {
        final var switchScope = (SwitchScope) scope;
        final var selectorElement = switchScope.getSelectorElement();

        final TypeElement selectorTypeElement = selectorElement instanceof TypeElement te ? te
                : selectorElement instanceof VariableElement variableElement
                        && variableElement.asType().asElement() instanceof TypeElement te2 ? te2
                : null;
        if (selectorTypeElement != null
                && selectorTypeElement.getKind() == ElementKind.ENUM
                && constantCaseLabel.getExpression() instanceof IdentifierTree identifierTree) {
            final var typeElement = selectorTypeElement;

            final var name = identifierTree.getName();

            ElementFilter.enumConstantByName(typeElement, name)
                    .ifPresent(enumConstant -> {
                        identifierTree.setSymbol(enumConstant);

                        final var currentClass = scope.getCurrentClass();
                        compilerContext.getEnumUsageMap().registerEnumUsage(currentClass, enumConstant);
                    });

            return defaultAnswer(constantCaseLabel, scope);
        }

        return super.visitConstantCaseLabel(constantCaseLabel, scope);
    }

    @Override
    public Object visitAssignment(final AssignmentExpressionTree assignmentExpressionTree, final Scope scope) {
        final var left = (IdentifierTree) assignmentExpressionTree.getLeft();
        final var methodName = left.getName();

        final var currentClass = scope.getCurrentClass();

        final var annotationMethods = currentClass.getEnclosedElements();

        final var resolvedMethod = ElementFilter.methodsIn(annotationMethods).stream()
                .filter(method -> method.getSimpleName().equals(methodName))
                .filter(method -> method.getParameters().isEmpty())
                .findFirst()
                .orElse(null);

        acceptTree(assignmentExpressionTree.getRight(), scope);

        final var right = assignmentExpressionTree.getRight();
        final Attribute attributeValue;

        if (right instanceof LiteralExpressionTree literalExpressionTree) {
            attributeValue = AnnotationBuilder.createConstantValue(literalExpressionTree.getLiteral());
        } else if (right instanceof NewArrayExpression newArrayExpression) {
            var type = (ArrayType) newArrayExpression.getType();
            final TypeMirror componentType;

            if (type != null) {
                componentType = type.getComponentType();
            } else if (!newArrayExpression.getElements().isEmpty()) {
                componentType = newArrayExpression.getElements().getFirst().getType();
            } else {
                componentType = null;
            }

            final var values = newArrayExpression.getElements().stream()
                    .map(this::createAnnotationValue)
                    .toList();
            attributeValue = AnnotationBuilder.createArrayValue(
                    componentType,
                    values
            );
        } else {
            acceptTree(right, scope);
            attributeValue = createAttribute(right.getType());
        }

        left.setSymbol(resolvedMethod);

        return new Pair<>(
                resolvedMethod,
                attributeValue
        );
    }

    private Attribute createAttribute(final TypeMirror type) {
        if (type instanceof DeclaredType declaredType) {
            if (Constants.CLAZZ.equals(declaredType.asTypeElement().getQualifiedName())) {
                return new CClassAttribute(type);
            }
        }
        return null;
    }

    private AnnotationValue createAnnotationValue(final ExpressionTree expressionTree) {
        if (expressionTree instanceof LiteralExpressionTree literalExpressionTree) {
            return AnnotationBuilder.createConstantValue(literalExpressionTree.getLiteral());
        }
        return null;
    }

    @Override
    public Object visitNewArray(final NewArrayExpression newArrayExpression, final Scope scope) {
        if (newArrayExpression.getElementType() != null) {
            acceptTree(newArrayExpression.getElementType(), scope);
        }

        final var dimensions = newArrayExpression.getDimensions();
        if (dimensions != null) {
            for (final var dim : dimensions) {
                acceptTree(dim, scope);
            }
        }

        final var elementType = newArrayExpression.getElementType() != null
                ? newArrayExpression.getElementType().getType()
                : null;

        if (elementType != null) {
            // One array level per dimension expression (`new int[2][3]` is
            // int[][]); trailing empty dimensions are already part of the
            // element type, and with an initializer there are none.
            TypeMirror arrayType = elementType;
            final int levels = Math.max(1, dimensions != null ? dimensions.size() : 0);
            for (int i = 0; i < levels; i++) {
                arrayType = types.getArrayType(arrayType);
            }
            newArrayExpression.setType(arrayType);
        }

        if (newArrayExpression.getElements() != null) {
            // A nested initializer (`{{1}, {2}}`) has no element type of its
            // own: it is an array of this array's component type.
            final TypeMirror ownType = newArrayExpression.getType();
            for (final var element : newArrayExpression.getElements()) {
                if (element instanceof NewArrayExpression nested && nested.getElementType() == null
                        && nested.getType() == null && ownType instanceof ArrayType ownArray) {
                    nested.setType(ownArray.getComponentType());
                }
                if (ownType instanceof ArrayType ownArray && isFunctionalInterface(ownArray.getComponentType())) {
                    for (final var lambda : targetTypedLambdas(element)) {
                        lambdaCheck(lambda, ownArray.getComponentType());
                    }
                }
                acceptTree(element, scope);
                if (ownType instanceof ArrayType ownArray && isFunctionalInterface(ownArray.getComponentType())) {
                    for (final var lambda : targetTypedLambdas(element)) {
                        resetImplicitLambdaParameters(lambda);
                        postResolve(lambda, ownArray.getComponentType(), scope);
                    }
                }
            }
        }

        return defaultAnswer(newArrayExpression, scope);
    }

    private TypeMirror captureLambdaParamType(final TypeMirror type) {
        if (type instanceof WildcardType wildcardType) {
            final var bound = wildcardType.getBound();
            if (bound != null) {
                return bound;
            }
            return types.getObjectType();
        }
        return type;
    }

    private String boxedClassName(final TypeKind kind) {
        switch (kind) {
            case BOOLEAN:
                return "java.lang.Boolean";
            case BYTE:
                return "java.lang.Byte";
            case CHAR:
                return "java.lang.Character";
            case SHORT:
                return "java.lang.Short";
            case INT:
                return "java.lang.Integer";
            case LONG:
                return "java.lang.Long";
            case FLOAT:
                return "java.lang.Float";
            case DOUBLE:
                return "java.lang.Double";
            case VOID:
                return "java.lang.Void";
            default:
                return null;
        }
    }

    private TypeMirror arrayAccessLeafType(final ArrayAccessExpressionTree arrayAccessExpressionTree) {
        final var expression = arrayAccessExpressionTree.getExpression();
        final TypeMirror base;
        if (expression instanceof ArrayAccessExpressionTree inner) {
            base = arrayAccessLeafType(inner);
        } else if (expression != null) {
            base = expression.getType() != null
                    ? expression.getType()
                    : compilerContext.getTreeUtils().typeOf(expression);
        } else {
            base = null;
        }
        return base instanceof ArrayType arrayType
                ? arrayType.getComponentType()
                : base;
    }

    private Element resolveAfterEnclosingCompletion(final String name,
                                                    final Scope scope) {
        var current = scope;
        while (current != null) {
            final var cc = current.getCurrentClass();
            if (cc != null && cc instanceof Symbol symbol) {
                symbol.complete();
            }
            current = current.getParent();
        }

        final var symbol = scope.resolve(name);
        if (symbol != null) {
            return symbol;
        }
        for (var cls = scope.getCurrentClass(); cls != null; cls = cls.getEnclosingElement() instanceof TypeElement ? (TypeElement) cls.getEnclosingElement() : null) {
            final var found = cls.getEnclosedElements().stream()
                    .filter(e -> e.getKind() == ElementKind.FIELD || e.getKind() == ElementKind.ENUM_CONSTANT)
                    .filter(e -> e.getSimpleName().equals(name))
                    .findFirst()
                    .orElse(null);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private TypeElement enclosingTypeOf(final TypeElement clazz) {
        return clazz.getEnclosingElement() instanceof TypeElement te ? te : null;
    }

    private Element fieldsOf(final TypeElement clazz, final String name) {
        return clazz.getEnclosedElements().stream()
                .filter(e -> e.getKind() == ElementKind.FIELD || e.getKind() == ElementKind.ENUM_CONSTANT)
                .filter(e -> e.getSimpleName().equals(name))
                .findFirst()
                .orElse(null);
    }

}