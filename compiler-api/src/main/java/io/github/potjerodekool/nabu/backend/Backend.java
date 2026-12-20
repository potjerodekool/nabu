package io.github.potjerodekool.nabu.backend;

import io.github.potjerodekool.nabu.backend.nativeimage.GraalVMNativeImageConfig;
import io.github.potjerodekool.nabu.backend.ir.IRModule;
import io.github.potjerodekool.nabu.util.CompileException;

import java.nio.file.Path;
import java.util.List;

public interface Backend {

    void compile(IRModule module, CompileOptions opts, Path output)
            throws CompileException;

    /**
     * Compileert meerdere modules in één compilatie. De standaardimplementatie
     * compileert elke module afzonderlijk (behoudt het bestaande gedrag voor
     * backends zonder cross-module kennis). Een backend die object-model-
     * informatie over klassen heen deelt (bv. super-velden, override-slots)
     * kan dit overschrijven met een echte batch-compilatie.
     */
    /**
     * Of deze backend een gesloten wereld bouwt: dan compileert de compiler
     * naast de broncode ook de bytecode van de JDK en van de libraries op het
     * classpath die het programma kan bereiken (zie
     * {@code BytecodeReachabilityCompiler}). Een JVM-backend gebruikt die
     * klassen gewoon tijdens het draaien.
     */
    default boolean compilesLibraryBytecode() {
        return false;
    }

    /**
     * What has to be readable through reflection although no configuration names it (the tests of a test runner).
     * Called before {@link #compileAll}.
     */
    default void registerReflection(List<GraalVMNativeImageConfig.ReflectEntry> entries) {
    }

    default void compileAll(List<IRModule> modules, CompileOptions opts, Path output)
            throws CompileException {
        for (IRModule module : modules) {
            compile(module, opts, output);
        }
    }
}
