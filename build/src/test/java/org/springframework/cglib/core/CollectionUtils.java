package org.springframework.cglib.core;

import java.util.Collection;

/** Stands in for Spring's class of this name, so that {@code CglibMethodOrderTest} has calls of the shape that it looks for. */
public final class CollectionUtils {

    private CollectionUtils() {
    }

    public static Collection<?> filter(final Collection<?> values) {
        return values;
    }
}
