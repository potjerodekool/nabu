package io.github.potjerodekool.nabu.compiler.impl;

import io.github.potjerodekool.nabu.compiler.ast.symbol.builder.impl.ElementBuildersImpl;
import io.github.potjerodekool.nabu.compiler.extension.PluginRegistry;
import io.github.potjerodekool.nabu.compiler.io.impl.NabuCFileManager;
import io.github.potjerodekool.nabu.lang.model.element.ModuleElement;
import io.github.potjerodekool.nabu.lang.model.element.builder.ElementBuilders;
import io.github.potjerodekool.nabu.compiler.resolve.method.impl.CompleteMethodResolver;
import io.github.potjerodekool.nabu.log.LogLevel;
import io.github.potjerodekool.nabu.compiler.resolve.impl.SymbolTable;
import io.github.potjerodekool.nabu.compiler.util.impl.TypesImpl;
import io.github.potjerodekool.nabu.lang.spi.LanguageParser;
import io.github.potjerodekool.nabu.log.Logger;
import io.github.potjerodekool.nabu.resolve.ArgumentBoxer;
import io.github.potjerodekool.nabu.resolve.ClassElementLoader;
import io.github.potjerodekool.nabu.compiler.resolve.method.MethodResolver;
import io.github.potjerodekool.nabu.resolve.scope.Scope;
import io.github.potjerodekool.nabu.resolve.spi.ElementResolver;
import io.github.potjerodekool.nabu.tools.*;
import io.github.potjerodekool.nabu.compiler.resolve.impl.ArgumentBoxerImpl;
import io.github.potjerodekool.nabu.compiler.resolve.impl.SymbolGenerator;
import io.github.potjerodekool.nabu.compiler.resolve.impl.TypeEnter;
import io.github.potjerodekool.nabu.compiler.util.impl.ElementsImpl;
import io.github.potjerodekool.nabu.tree.TreeUtils;
import io.github.potjerodekool.nabu.type.TypeMirror;
import io.github.potjerodekool.nabu.util.Elements;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public class CompilerContextImpl implements CompilerContext {

    public static class Key<T> {}

    private final Logger logger = Logger.getLogger(CompilerContextImpl.class.getName());
    private final NabuCFileManager fileManager;
    private final CompilerOptions compilerOptions;
    private final Elements elements;
    private final MethodResolver methodResolver;
    private final ArgumentBoxer argumentBoxer;
    private final SymbolGenerator symbolGenerator;
    private final EnumUsageMap enumUsageMap = new EnumUsageMap();
    private final PluginRegistry pluginRegistry;
    private final Modules modules;
    private TypesImpl types;
    private TreeUtils treeUtils;

    private final Map<Key<?>, Object> data = new HashMap<>();
    private final Map<Class<?>, Key<?>> keyTable = new HashMap<>();

    public CompilerContextImpl(final NabuCFileManager fileManager,
                               final CompilerOptions compilerOptions,
                               final PluginRegistry pluginRegistry,
                               final Factory<ClassElementLoader> loaderFactory) {
        this.fileManager = fileManager;
        this.compilerOptions = compilerOptions;
        this.pluginRegistry = pluginRegistry;
        put(FileManager.class, fileManager);
        put(TypeEnter.class, (Factory<TypeEnter>) TypeEnter::new);
        put(ClassElementLoader.class, loaderFactory);
        pluginRegistry.registerPlugins(this);
        fileManager.initialize(pluginRegistry);

        this.elements = new ElementsImpl(this);
        //this.methodResolver = new MethodResolverImpl(elements, getTypes());
        this.methodResolver = new CompleteMethodResolver(elements, types, getTreeUtils(), get(TypeEnter.class));

        this.argumentBoxer = new ArgumentBoxerImpl(this);

        this.symbolGenerator = new SymbolGenerator(this);
        this.modules = new ModulesImpl(getSymbolTable());
    }

    public <T> T get(final Key<T> key) {
        var value = this.data.get(key);

        if (value instanceof Factory<?> factory) {
            value = factory.create(this);
            this.data.put(key, value);
        }

        return (T) value;
    }

    public <T> void put(final Key<T> key,
                        final T data) {
        this.data.put(key, data);
    }

    public <T> void put(final Key<T> key,
                        final Factory<T> data) {
        this.data.put(key, data);
    }

    public <T> T get(final Class<T> classKey) {
        final var key = toKey(classKey);
        return get(key);
    }

    public <T> void put(final Class<T> type,
                        final T data) {
        final var key = toKey(type);
        put(key, data);
    }

    public <T> void put(final Class<T> type,
                        final Factory<T> data) {
        final var key = toKey(type);
        put(key, data);
    }

    private <T> Key<T> toKey(final Class<T> clazz) {
        Key<T> key = (Key<T>) this.keyTable.get(clazz);

        if (key == null) {
            key = new Key<>();
            this.keyTable.put(clazz, key);
        }

        return key;
    }

    @Override
    public NabuCFileManager getFileManager() {
        return fileManager;
    }

    /**
     * Lets go of the symbols (packages, classes, modules) once nothing resolves names any more: they are of no use
     * to a backend that works on the IR, and for a large program they are a lot of memory.
     */
    public void releaseSymbols() {
        getSymbolTable().release();
    }

    public SymbolTable getSymbolTable() {
        return SymbolTable.getInstance(this);
    }

    @Override
    public ClassElementLoader getClassElementLoader() {
        return get(ClassElementLoader.class);
    }

    @Override
    public TypesImpl getTypes() {
        if (this.types == null) {
            this.types = new TypesImpl(getSymbolTable());
        }

        return types;
    }

    @Override
    public Elements getElements() {
        return elements;
    }

    /**
     * @return Return the resolver to resolve method calls.
     */
    public MethodResolver getMethodResolver() {
        return methodResolver;
    }

    public ArgumentBoxer getArgumentBoxer() {
        return argumentBoxer;
    }

    @Override
    public void close() {
        close(this.fileManager);
        close(this.getClassElementLoader());
    }

    private void close(final AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (final Exception e) {
            logger.log(LogLevel.ERROR, "Failed to close " + closeable.getClass().getName(), e);
        }
    }

    public TypeEnter getTypeEnter() {
        return get(TypeEnter.class);
    }

    public EnumUsageMap getEnumUsageMap() {
        return enumUsageMap;
    }

    public SymbolGenerator getSymbolGenerator() {
        return symbolGenerator;
    }

    @Override
    public Optional<ElementResolver> findSymbolResolver(final TypeMirror searchType,
                                                        final Scope scope) {
        return this.pluginRegistry.getExtensionManager()
                .findSymbolResolver(searchType, scope);
    }

    @Override
    public ElementBuilders getElementBuilders() {
        return ElementBuildersImpl.getInstance();
    }

    @Override
    public TreeUtils getTreeUtils() {
        if (treeUtils == null) {
            this.treeUtils = new TreeUtils(getTypes());
        }

        return treeUtils;
    }

    public PluginRegistry getPluginRegistry() {
        return pluginRegistry;
    }

    @Override
    public CompilerOptions getCompilerOptions() {
        return compilerOptions;
    }

    @Override
    public Modules getModules() {
        return modules;
    }

    @Override
    public Optional<LanguageParser> getLanguageParser(final FileObject.Kind kind) {
        return this.pluginRegistry.getLanguageParserManager()
                .getLanguageParser(kind);
    }

    private final java.util.concurrent.atomic.AtomicInteger boundReceivers = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * The number in the name of the next captured receiver of a bound method reference. Counted per compilation: the names are
     * unique in a method even across resolver instances, and a second compilation in the same JVM gives the same classes.
     */
    public int nextBoundReceiver() {
        return boundReceivers.getAndIncrement();
    }
}

class ModulesImpl implements Modules {
    private final SymbolTable symbolTable;

    public ModulesImpl(final SymbolTable symbolTable) {
        this.symbolTable = symbolTable;
    }

    @Override
    public ModuleElement getNoModule() {
        return SymbolTable.NO_MODULE;
    }

    @Override
    public ModuleElement getUnnamedModule() {
        return this.symbolTable.getUnnamedModule();
    }

    @Override
    public ModuleElement getJavaBase() {
        return symbolTable.getJavaBase();
    }

    @Override
    public ModuleElement getModule(final String name) {
        return symbolTable.getModule(name);
    }
}
