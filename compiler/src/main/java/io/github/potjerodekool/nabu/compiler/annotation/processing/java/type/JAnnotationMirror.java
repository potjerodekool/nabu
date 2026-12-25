package io.github.potjerodekool.nabu.compiler.annotation.processing.java.type;

import java.util.LinkedHashMap;
import io.github.potjerodekool.nabu.compiler.annotation.processing.java.element.ElementWrapperFactory;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.type.DeclaredType;
import java.util.Map;
import java.util.stream.Collectors;

public class JAnnotationMirror implements AnnotationMirror {

    private final io.github.potjerodekool.nabu.lang.model.element.AnnotationMirror original;
    private final DeclaredType annotationType;
    private Map<ExecutableElement, AnnotationValue> elementValues;

    public JAnnotationMirror(final io.github.potjerodekool.nabu.lang.model.element.AnnotationMirror annotationMirror) {
        this.original = annotationMirror;
        this.annotationType = (DeclaredType) TypeWrapperFactory.wrap(annotationMirror.getAnnotationType());
    }

    @Override
    public DeclaredType getAnnotationType() {
        return annotationType;
    }

    @Override
    public Map<? extends ExecutableElement, ? extends AnnotationValue> getElementValues() {
        if (elementValues == null) {
            this.elementValues = original.getElementValues().entrySet().stream()
                    .collect(Collectors.toMap(
                            it -> (ExecutableElement) ElementWrapperFactory.wrap(it.getKey()),
                            it -> ElementWrapperFactory.wrap(it.getValue()),
                        (first, second) -> {
                            throw new IllegalStateException("an annotation element is given twice");
                        },
                        LinkedHashMap::new));
        }
        return elementValues;
    }
}
