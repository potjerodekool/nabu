package io.github.potjerodekool.nabu.backend.ir;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IRAnnotationTest {

    /** The values are written into the executable in this order: it must be the order that was given, the same in every run. */
    @Test
    void theValuesKeepTheirOrderAndCannotBeChanged() {
        final var given = new LinkedHashMap<String, Object>();
        final var names = List.of("h", "c", "a", "j", "f", "b", "i", "e", "d", "g", "l", "k");
        names.forEach(name -> given.put(name, name));

        final var annotation = new IRAnnotation("p/Tag", given);
        given.put("z", "z");

        assertEquals(names, new ArrayList<>(annotation.values().keySet()));
        final Map<String, Object> values = annotation.values();
        assertThrows(UnsupportedOperationException.class, () -> values.put("y", "y"));
    }
}
