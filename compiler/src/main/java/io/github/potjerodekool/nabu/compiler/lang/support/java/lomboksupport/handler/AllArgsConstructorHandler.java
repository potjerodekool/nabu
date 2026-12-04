package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ElementKind;
import io.github.potjerodekool.nabu.lang.model.element.VariableElement;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tools.Constants;
import io.github.potjerodekool.nabu.type.TypeKind;
import io.github.potjerodekool.nabu.util.Types;

public class AllArgsConstructorHandler extends AbstractAnnotationHandler {

    private final CompilerContext compilerContext;
    private final Types types;

    public AllArgsConstructorHandler(final CompilerContext compilerContext) {
        this.compilerContext = compilerContext;
        this.types = compilerContext.getTypes();
    }

    @Override
    public String getAnnotationName() {
        return "lombok.AllArgsConstructor";
    }

    @Override
    public void handle(final ClassSymbol classSymbol) {
        final var fields = LombokAccessUtils.instanceFields(classSymbol, false, compilerContext);
        LombokAccessUtils.addConstructorFor(classSymbol, getAnnotationName(), fields, compilerContext);
    }
}
