package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.builder.impl.VariableSymbolBuilderImpl;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.frontend.desugar.lambda.TypeExpressionCreator;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ElementKind;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tree.Modifiers;
import io.github.potjerodekool.nabu.tree.TreeMaker;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;
import io.github.potjerodekool.nabu.tree.element.Kind;
import io.github.potjerodekool.nabu.tree.element.impl.CClassDeclaration;
import io.github.potjerodekool.nabu.tree.expression.ExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.impl.CFieldAccessExpressionTree;
import io.github.potjerodekool.nabu.tree.expression.impl.CIdentifierTree;
import io.github.potjerodekool.nabu.tree.statement.builder.VariableDeclaratorTreeBuilder;
import io.github.potjerodekool.nabu.type.ExecutableType;

import java.util.List;

/**
 * The logger annotations ({@code @Slf4j}, {@code @Log}, ...): the class gets
 * {@code private static final Logger log = Factory.method(C.class);} ({@code C.class.getName()} for java.util.logging).
 * The field is a normal field tree, so the class initializer and the code of the class see it like a field in the source.
 */
public class LoggerHandler extends AbstractAnnotationHandler {

    private final CompilerContext compilerContext;
    private final String annotationName;
    private final String loggerType;
    private final String factoryType;
    private final String factoryMethod;
    private final boolean byName;
    private final boolean noArgument;

    public LoggerHandler(final CompilerContext compilerContext,
                         final String annotationName,
                         final String loggerType,
                         final String factoryType,
                         final String factoryMethod,
                         final boolean byName) {
        this(compilerContext, annotationName, loggerType, factoryType, factoryMethod, byName, false);
    }

    /** {@code noArgument}: the factory method has no parameter (Flogger: {@code forEnclosingClass()}). */
    public LoggerHandler(final CompilerContext compilerContext,
                         final String annotationName,
                         final String loggerType,
                         final String factoryType,
                         final String factoryMethod,
                         final boolean byName,
                         final boolean noArgument) {
        this.noArgument = noArgument;
        this.compilerContext = compilerContext;
        this.annotationName = annotationName;
        this.loggerType = loggerType;
        this.factoryType = factoryType;
        this.factoryMethod = factoryMethod;
        this.byName = byName;
    }

    @Override
    public String getAnnotationName() {
        return annotationName;
    }

    @Override
    public void handle(final ClassDeclaration classDeclaration,
                       final ClassSymbol clazz) {
        final var config = io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokConfig.of(compilerContext, clazz);
        final var fieldName = config.get("lombok.log.fieldName") != null ? config.get("lombok.log.fieldName") : "log";
        final boolean isStatic = config.bool("lombok.log.fieldIsStatic", true);
        if (!(classDeclaration instanceof CClassDeclaration declaration)
                || ElementFilter.fieldsIn(clazz.getEnclosedElements()).stream().anyMatch(field -> fieldName.equals(field.getSimpleName()))) {
            return;
        }

        final var module = clazz.getModuleElement();
        final var loader = compilerContext.getClassElementLoader();
        final var logger = loader.loadClass(module, loggerType);
        final var factory = loader.loadClass(module, factoryType);
        if (logger == null || factory == null) {
            return;
        }
        final var wanted = byName ? "java.lang.String" : "java.lang.Class";
        final var method = ElementFilter.methodsIn(factory.getEnclosedElements()).stream()
                .filter(it -> factoryMethod.equals(it.getSimpleName())
                        && (noArgument ? it.getParameters().isEmpty()
                        : it.getParameters().size() == 1
                        && wanted.equals(String.valueOf(it.getParameters().getFirst().asType().getClassName()).replace('/', '.'))))
                .findFirst()
                .orElse(null);
        if (method == null) {
            return;
        }

        // C.class, or C.class.getName()
        final var classType = clazz.asType();
        final var typeTree = classType.accept(new TypeExpressionCreator(), null);
        typeTree.setType(classType);
        final var classLiteral = TreeMaker.classLiteralTree(typeTree, -1, -1);
        classLiteral.getField().setType(classType);
        ExpressionTree argument = classLiteral;
        if (byName) {
            final var classElement = loader.loadClass(module, "java.lang.Class");
            final var getName = ElementFilter.methodsIn(classElement.getEnclosedElements()).stream()
                    .filter(it -> "getName".equals(it.getSimpleName()) && it.getParameters().isEmpty())
                    .findFirst()
                    .orElseThrow();
            final var selector = new CFieldAccessExpressionTree(classLiteral, new CIdentifierTree("getName"));
            selector.setType(classElement.asType());
            final var call = TreeMaker.methodInvocationTree(selector, List.of(), List.of(), -1, -1);
            call.setMethodType((ExecutableType) getName.asType());
            call.setType(getName.getReturnType());
            argument = call;
        }

        final var factoryTree = factory.asType().accept(new TypeExpressionCreator(), null);
        factoryTree.setType(factory.asType());
        final var selector = new CFieldAccessExpressionTree(factoryTree, new CIdentifierTree(factoryMethod));
        selector.setType(factory.asType());
        final var invocation = TreeMaker.methodInvocationTree(selector, List.of(), noArgument ? List.<ExpressionTree>of() : List.of(argument), -1, -1);
        invocation.setMethodType((ExecutableType) method.asType());
        invocation.setType(method.getReturnType());

        final var fieldType = logger.asType().accept(new TypeExpressionCreator(), null);
        fieldType.setType(logger.asType());
        final long flags = Flags.PRIVATE | (isStatic ? Flags.STATIC : 0) | Flags.FINAL;
        final var name = new CIdentifierTree(fieldName);
        final var field = new VariableDeclaratorTreeBuilder()
                .kind(Kind.FIELD)
                .variableType(fieldType)
                .name(name)
                .modifiers(new Modifiers(flags))
                .value(invocation)
                .build();

        final var symbol = new VariableSymbolBuilderImpl()
                .kind(ElementKind.FIELD)
                .simpleName(fieldName)
                .type(logger.asType())
                .flags(flags)
                .build();
        field.getName().setSymbol(symbol);
        clazz.addEnclosedElement(symbol);
        declaration.enclosedElement(field);
    }
}
