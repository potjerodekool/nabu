package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokMembers;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ExecutableElement;
import io.github.potjerodekool.nabu.lang.model.element.VariableElement;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.type.TypeMirror;

import java.util.Optional;

/**
 * {@code @With}: {@code withName(value)} returns a copy of the object with that field replaced. Like Lombok, it
 * calls the constructor of all fields, which the class has to have (for example from {@code @AllArgsConstructor}).
 */
public class WithHandler extends AbstractAccessorAnnotationHandler {

    private final CompilerContext compilerContext;

    public WithHandler(final CompilerContext compilerContext) {
        this.compilerContext = compilerContext;
    }

    @Override
    public String getAnnotationName() {
        return "lombok.With";
    }

    @Override
    protected String accessorName(final VariableElement field) {
        return LombokAccessUtils.withName(field, compilerContext);
    }

    @Override
    protected Optional<ExecutableElement> findAccessorMethod(final String name,
                                                             final TypeMirror fieldType,
                                                             final ClassSymbol classDeclaration) {
        return ElementFilter.methodsIn(LombokAccessUtils.declared(classDeclaration)).stream()
                .filter(method -> name.equals(method.getSimpleName()))
                .filter(method -> method.getParameters().size() == 1)
                .findFirst();
    }

    @Override
    protected void addAccessorMethod(final VariableElement field,
                                     final long accessLevel,
                                     final ClassSymbol classDeclaration) {
        // a final field with an initializer is not a parameter of the constructor: no copy can change it
        if (LombokMembers.of(compilerContext).isInitializedFinal(classDeclaration, field.getSimpleName())) {
            return;
        }
        LombokAccessUtils.addWithMethod(field, accessLevel, classDeclaration, compilerContext);
    }
}
