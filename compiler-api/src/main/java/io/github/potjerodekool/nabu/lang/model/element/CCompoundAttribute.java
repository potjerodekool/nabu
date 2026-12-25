package io.github.potjerodekool.nabu.lang.model.element;
import java.util.LinkedHashMap;
import io.github.potjerodekool.nabu.type.DeclaredType;

import java.util.Map;
import java.util.Objects;

/**
 * Implementation of CompoundAttribute.
 */
public final class CCompoundAttribute extends AbstractAttribute implements CompoundAttribute {

    private final DeclaredType annotationType;
    /** In the order of the source: what is written to a class file must not depend on hash codes, which differ from run to run. */
    private final Map<ExecutableElement, AnnotationValue> values = new LinkedHashMap<>();

    public CCompoundAttribute(final DeclaredType annotationType,
                              final Map<ExecutableElement, AnnotationValue> values) {
        this.annotationType = annotationType;
        this.values.putAll(values);
        validateValues();
    }

    @Override
    public DeclaredType getAnnotationType() {
        return annotationType;
    }

    @Override
    public DeclaredType getType() {
        return getAnnotationType();
    }

    public void addValue(final ExecutableElement name,
                         final AnnotationValue value) {
        this.values.put(name, value);
        validateValues();
    }

    private void validateValues() {
        this.values.forEach((k, v) -> {
            Objects.requireNonNull(k);
            Objects.requireNonNull(v);
        });
    }

    @Override
    public Map<? extends ExecutableElement, ? extends AnnotationValue> getElementValues() {
        return values;
    }

}
