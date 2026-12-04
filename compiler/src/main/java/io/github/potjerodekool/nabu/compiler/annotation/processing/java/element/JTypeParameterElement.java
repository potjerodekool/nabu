package io.github.potjerodekool.nabu.compiler.annotation.processing.java.element;

import io.github.potjerodekool.nabu.compiler.annotation.processing.java.type.TypeWrapperFactory;
import io.github.potjerodekool.nabu.lang.model.element.TypeParameterElement;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementVisitor;
import javax.lang.model.type.TypeMirror;
import java.util.List;

public class JTypeParameterElement extends JElement<TypeParameterElement> implements javax.lang.model.element.TypeParameterElement {

    private final Element genericElement;
    // wrapped when asked for: the bound of B extends P<C, B> contains B again
    private List<TypeMirror> bounds;

    protected JTypeParameterElement(final TypeParameterElement original) {
        super(original);
        this.genericElement = ElementWrapperFactory.wrap(original.getGenericElement());
    }

    @Override
    public Element getGenericElement() {
        return genericElement;
    }

    @Override
    public List<? extends TypeMirror> getBounds() {
        if (bounds == null) {
            bounds = getOriginal().getBounds().stream()
                    .map(TypeWrapperFactory::wrap)
                    .toList();
        }
        return bounds;
    }

    @Override
    public <R, P> R accept(final ElementVisitor<R, P> v, final P p) {
        return v.visitTypeParameter(this, p);
    }
}
