package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;

/** {@code @EqualsAndHashCode}: {@code equals} and {@code hashCode} over the fields that are not static or transient. */
public class EqualsAndHashCodeHandler extends AbstractAnnotationHandler {

    private final CompilerContext context;

    public EqualsAndHashCodeHandler(final CompilerContext context) {
        this.context = context;
    }

    @Override
    public String getAnnotationName() {
        return "lombok.EqualsAndHashCode";
    }

    @Override
    public void handle(final ClassDeclaration classDeclaration, final ClassSymbol classSymbol) {
        ObjectMethods.addEqualsAndHashCode(classDeclaration, classSymbol, context);
    }
}
