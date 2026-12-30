package io.github.potjerodekool.nabu.security.code;

import org.objectweb.asm.tree.ClassNode;

import java.util.List;

/** A class that is analysed. */
public record AnalyzedClass(ClassNode node) {

    /** The name with dots. */
    public String name() {
        return node.name.replace('/', '.');
    }

    /**
     * The source file as the package and the name that the class file gives, {@code com/example/Orders.java}; the source directory it is in is not
     * known from a class file. null if the class file does not name it.
     */
    public String sourcePath() {
        if (node.sourceFile == null) {
            return null;
        }
        final int slash = node.name.lastIndexOf('/');
        return node.name.substring(0, slash + 1) + node.sourceFile;
    }

    public List<AnalyzedMethod> methods() {
        return node.methods.stream().map(m -> new AnalyzedMethod(this, m)).toList();
    }
}
