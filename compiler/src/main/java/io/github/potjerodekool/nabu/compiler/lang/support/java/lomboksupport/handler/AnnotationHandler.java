package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.VariableSymbol;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;

public interface AnnotationHandler {
    String getAnnotationName();

    default void handle(final ClassSymbol classSymbol) {
    }

    /** For a handler that adds a member with a tree (a field with an initializer). */
    default void handle(ClassDeclaration classDeclaration,
                        ClassSymbol classSymbol) {
    }

    default void handle(VariableSymbol field,
                        ClassSymbol classSymbol) {
    }
}
