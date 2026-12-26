package io.github.potjerodekool.nabu.type;

import java.util.List;

/**
 * A union type.
 * <p>
 * Used in a multi catch block.
 * <pre>{@code
 * try {
 *     //Do something
 * } catch (IOException | ParseException e) {
 *     //Handle exception
 * }
 * }</pre>
 */
public interface UnionType extends TypeMirror {
    List<? extends TypeMirror> getAlternatives();
}
