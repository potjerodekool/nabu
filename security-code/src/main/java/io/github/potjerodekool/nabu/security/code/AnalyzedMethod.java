package io.github.potjerodekool.nabu.security.code;

import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.List;

/** A method that is analysed: its owner, name and descriptor tell it from every other, overloads too. */
public record AnalyzedMethod(AnalyzedClass owner, MethodNode node) {

    public String name() {
        return node.name;
    }

    public String descriptor() {
        return node.desc;
    }

    /** The line of an instruction of this method, or 0 if the class was compiled without line numbers. */
    public int line(final AbstractInsnNode instruction) {
        for (var at = instruction; at != null; at = at.getPrevious()) {
            if (at instanceof LineNumberNode line) {
                return line.line;
            }
        }
        return 0;
    }

    /**
     * The annotations of the parameters, as type names with dots, one list per parameter of the descriptor. Kept at run time or only in the
     * class file: both count. A compiler may give fewer lists than there are parameters (the constructor of an inner class or an enum has
     * parameters of its own in front); the lists are then those of the last parameters.
     */
    public List<List<String>> parameterAnnotations() {
        final int count = Type.getArgumentTypes(node.desc).length;
        final var result = new ArrayList<ArrayList<String>>(count);
        for (int i = 0; i < count; i++) {
            result.add(new ArrayList<>());
        }
        add(result, node.visibleParameterAnnotations, node.visibleAnnotableParameterCount);
        add(result, node.invisibleParameterAnnotations, node.invisibleAnnotableParameterCount);
        return result.stream().<List<String>>map(List::copyOf).toList();
    }

    private static void add(final List<ArrayList<String>> result, final List<AnnotationNode>[] annotations, final int annotable) {
        if (annotations == null) {
            return;
        }
        final int lists = annotable > 0 ? Math.min(annotable, annotations.length) : annotations.length;
        final int offset = Math.max(0, result.size() - lists);
        for (int i = 0; i < lists && offset + i < result.size(); i++) {
            if (annotations[i] != null) {
                for (final var annotation : annotations[i]) {
                    result.get(offset + i).add(Type.getType(annotation.desc).getClassName());
                }
            }
        }
    }
}
