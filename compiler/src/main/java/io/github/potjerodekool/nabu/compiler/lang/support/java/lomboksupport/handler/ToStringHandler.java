package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;

/** {@code @ToString}: {@code Name(field=value, ...)} for the fields of the class that are not static or transient. */
public class ToStringHandler extends AbstractAnnotationHandler {

    private final CompilerContext context;

    public ToStringHandler(final CompilerContext context) {
        this.context = context;
    }

    @Override
    public String getAnnotationName() {
        return "lombok.ToString";
    }

    @Override
    public void handle(final ClassDeclaration classDeclaration, final ClassSymbol classSymbol) {
        ObjectMethods.addToString(classDeclaration, classSymbol, context);
    }
}
