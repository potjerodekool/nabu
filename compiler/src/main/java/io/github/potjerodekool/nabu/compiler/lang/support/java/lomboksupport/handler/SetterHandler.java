package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ElementKind;
import io.github.potjerodekool.nabu.lang.model.element.ExecutableElement;
import io.github.potjerodekool.nabu.lang.model.element.VariableElement;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.type.TypeKind;
import io.github.potjerodekool.nabu.type.TypeMirror;
import io.github.potjerodekool.nabu.util.Types;

import java.util.Optional;

/**
 * Adds getters to the AST when @Setter is used.
 */
public class SetterHandler extends AbstractAccessorAnnotationHandler {

    private final CompilerContext compilerContext;
    private final Types types;

    public SetterHandler(final CompilerContext compilerContext) {
        this.compilerContext = compilerContext;
        this.types = compilerContext.getTypes();
    }

    @Override
    public String getAnnotationName() {
        return "lombok.Setter";
    }

    @Override
    protected String accessorName(final VariableElement field) {
        return LombokAccessUtils.setterName(field, compilerContext);
    }

    @Override
    protected Optional<ExecutableElement> findAccessorMethod(final String setterName, final TypeMirror fieldType, final ClassSymbol classDeclaration) {
        return ElementFilter.methodsIn(LombokAccessUtils.declared(classDeclaration)).stream()
                .filter(method -> setterName.equals(method.getSimpleName()))
                .filter(method -> method.getParameters().size() == 1)
                .filter(method -> types.isSameType(method.getParameters().getFirst().asType(), fieldType))
                .findFirst();
    }

    @Override
    protected boolean appliesTo(final VariableElement field) {
        return !field.isFinal();
    }

    @Override
    protected void addAccessorMethod(final VariableElement field, final long accessLevel, final ClassSymbol classDeclaration) {
        LombokAccessUtils.addSetterMethod(field, accessLevel, classDeclaration, compilerContext);
    }
}
