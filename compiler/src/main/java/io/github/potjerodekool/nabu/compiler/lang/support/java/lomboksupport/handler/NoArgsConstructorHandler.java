package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokMembers;
import io.github.potjerodekool.nabu.lang.model.element.Element;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ElementKind;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tools.Constants;
import io.github.potjerodekool.nabu.type.TypeKind;
import io.github.potjerodekool.nabu.util.Types;

public class NoArgsConstructorHandler extends AbstractAnnotationHandler {

    private final CompilerContext compilerContext;
    private final Types types;

    public NoArgsConstructorHandler(final CompilerContext compilerContext) {
        this.compilerContext = compilerContext;
        this.types = compilerContext.getTypes();
    }

    @Override
    public String getAnnotationName() {
        return "lombok.NoArgsConstructor";
    }

    @Override
    public void handle(final ClassSymbol classSymbol) {
        if (ElementFilter.constructorsIn(LombokAccessUtils.declared(classSymbol)).stream()
                .anyMatch(constructor -> constructor.getParameters().isEmpty())) {
            //Already has a no-arg constructor
            return;
        }

        final var finalFields = LombokAccessUtils.instanceFields(classSymbol, true, compilerContext);
        if (!finalFields.isEmpty()) {
            if (Boolean.TRUE.equals(LombokAccessUtils.option(classSymbol, getAnnotationName(), "force"))) {
                // force = true: the final fields are set to 0, false or null
                LombokAccessUtils.addConstructor(finalFields, classSymbol, compilerContext,
                        LombokAccessUtils.accessOption(classSymbol, getAnnotationName()), LombokMembers.Kind.FORCED_CONSTRUCTOR);
            }
            // otherwise the class has final fields that would not be set: no constructor
            return;
        }

        LombokAccessUtils.addConstructorFor(classSymbol, getAnnotationName(), java.util.List.of(), compilerContext);
    }
}
