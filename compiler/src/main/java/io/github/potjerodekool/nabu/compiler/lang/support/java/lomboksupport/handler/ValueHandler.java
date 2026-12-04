package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;

import java.util.Collections;

/**
 * {@code @Value}: a getter for each field and a constructor that takes all of them (the fields are final: no setters,
 * and a field with an initializer is not a parameter). The class does not get the final flag and the fields do not get
 * private final; {@code toString}, {@code equals} and {@code hashCode} are not made.
 */
public class ValueHandler extends AbstractAnnotationHandler {

    private final CompilerContext compilerContext;

    public ValueHandler(final CompilerContext compilerContext) {
        this.compilerContext = compilerContext;
    }

    @Override
    public String getAnnotationName() {
        return "lombok.Value";
    }

    @Override
    public void handle(final ClassSymbol classSymbol) {
        final var types = compilerContext.getTypes();

        ElementFilter.fieldsIn(classSymbol.getEnclosedElements()).stream()
                .filter(field -> !field.hasFlag(Flags.STATIC))
                .filter(field -> LombokAccessUtils.getterName(field, compilerContext) != null)
                .forEach(field -> {
                    if (LombokAccessUtils.findMethod(
                            LombokAccessUtils.getterName(field, compilerContext),
                            field.asType(),
                            Collections.emptyList(),
                            classSymbol,
                            types
                    ).isEmpty()) {
                        LombokAccessUtils.addGetterMethod(field, Flags.PUBLIC, classSymbol, compilerContext);
                    }
                });

        // unless the class has a constructor of its own
        if (ElementFilter.constructorsIn(LombokAccessUtils.declared(classSymbol)).isEmpty()) {
            LombokAccessUtils.addConstructor(
                    LombokAccessUtils.instanceFields(classSymbol, false, compilerContext),
                    classSymbol,
                    compilerContext
            );
        }
    }

    @Override
    public void handle(final ClassDeclaration classDeclaration,
                       final ClassSymbol classSymbol) {
        ObjectMethods.addToString(classDeclaration, classSymbol, compilerContext);
        ObjectMethods.addEqualsAndHashCode(classDeclaration, classSymbol, compilerContext);
    }
}
