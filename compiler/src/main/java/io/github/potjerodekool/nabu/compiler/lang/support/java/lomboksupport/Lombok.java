package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.VariableSymbol;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.tree.element.impl.CClassDeclaration;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler.*;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tools.FileObject;
import io.github.potjerodekool.nabu.tools.StandardLocation;
import io.github.potjerodekool.nabu.tree.Tree;
import io.github.potjerodekool.nabu.tree.TreeFilter;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;

import java.io.IOException;
import java.util.*;

/**
 * If lombok is on the classpath then classes are processed
 * and lombok annotations are handled by annotation handlers.
 */
public class Lombok {

    private final CompilerContext context;
    private DetectionState detectionState = DetectionState.RESOLVE;
    private final Map<String, AnnotationHandler> handlerMap = new HashMap<>();

    public Lombok(final CompilerContext context) {
        this.context = context;
    }

    /** Makes the annotation mirror of an annotation tree (for {@code onMethod_} and the like). */
    private java.util.function.Function<io.github.potjerodekool.nabu.tree.expression.AnnotationTree,
            io.github.potjerodekool.nabu.lang.model.element.AnnotationMirror> annotationResolver;

    public void apply(final ClassDeclaration classDeclaration,
                      final java.util.function.Function<io.github.potjerodekool.nabu.tree.expression.AnnotationTree,
                              io.github.potjerodekool.nabu.lang.model.element.AnnotationMirror> annotationResolver) {
        this.annotationResolver = annotationResolver;
        apply(classDeclaration);
    }

    public void apply(final ClassDeclaration classDeclaration) {
        detectLombok(context);

        if (detectionState == DetectionState.NOT_FOUND) {
            return;
        }

        acceptTree(classDeclaration);
    }

    private void detectLombok(final CompilerContext context) {
        if (detectionState == DetectionState.RESOLVE) {
            detectionState = DetectionState.NOT_FOUND;

            final var fileManager = context.getFileManager();
            final var files = fileManager.list(
                    StandardLocation.CLASS_PATH,
                    "META-INF",
                    Set.of(new FileObject.Kind(".MF", false)));

            final var iterator = files.iterator();
            final var properties = new Properties();
            String moduleName;

            while (detectionState == DetectionState.NOT_FOUND
                    && iterator.hasNext()) {
                final var file = iterator.next();
                properties.clear();
                try (var input = file.openInputStream()) {
                    properties.load(input);
                    moduleName = properties.getProperty("Automatic-Module-Name");

                    if ("lombok".equals(moduleName)) {
                        detectionState = DetectionState.FOUND;
                        initHandlers();
                    }
                } catch (final IOException ignored) {
                }
            }
        }
    }

    private void initHandlers() {
        final var getterHandler = new GetterHandler(context);
        final var setterHandler = new SetterHandler(context);
        final var requiredArgsConstructorHandler = new RequiredArgsConstructorHandler(context);

        registerHandler(getterHandler);
        registerHandler(setterHandler);
        registerHandler(new NoArgsConstructorHandler(context));
        registerHandler(requiredArgsConstructorHandler);
        registerHandler(new AllArgsConstructorHandler(context));
        registerHandler(new ValueHandler(context));
        registerHandler(new WithHandler(context));
        registerHandler(new CustomLogHandler(context));
        registerHandler(new DelegateHandler(context));
        registerHandler(new ToStringHandler(context));
        registerHandler(new EqualsAndHashCodeHandler(context));
        registerHandler(new LoggerHandler(context, "lombok.extern.slf4j.Slf4j", "org.slf4j.Logger", "org.slf4j.LoggerFactory", "getLogger", false));
        registerHandler(new LoggerHandler(context, "lombok.extern.slf4j.XSlf4j", "org.slf4j.ext.XLogger", "org.slf4j.ext.XLoggerFactory", "getXLogger", false));
        registerHandler(new LoggerHandler(context, "lombok.extern.log4j.Log4j2", "org.apache.logging.log4j.Logger", "org.apache.logging.log4j.LogManager", "getLogger", false));
        registerHandler(new LoggerHandler(context, "lombok.extern.apachecommons.CommonsLog", "org.apache.commons.logging.Log", "org.apache.commons.logging.LogFactory", "getLog", false));
        registerHandler(new LoggerHandler(context, "lombok.extern.jbosslog.JBossLog", "org.jboss.logging.Logger", "org.jboss.logging.Logger", "getLogger", false));
        registerHandler(new LoggerHandler(context, "lombok.extern.flogger.Flogger", "com.google.common.flogger.FluentLogger", "com.google.common.flogger.FluentLogger", "forEnclosingClass", false, true));
        registerHandler(new LoggerHandler(context, "lombok.extern.java.Log", "java.util.logging.Logger", "java.util.logging.Logger", "getLogger", true));
        registerHandler(new DataHandler(
                getterHandler,
                setterHandler,
                requiredArgsConstructorHandler,
                context
        ));
    }

    private void registerHandler(final AnnotationHandler annotationHandler) {
        this.handlerMap.put(annotationHandler.getAnnotationName(), annotationHandler);
    }

    private void acceptTree(final Tree tree) {
        if (Objects.requireNonNull(tree) instanceof ClassDeclaration classDeclaration) {
            prepareClass(classDeclaration);
            processClass(classDeclaration, (ClassSymbol) classDeclaration.getClassSymbol());
            processFields(classDeclaration, (ClassSymbol) classDeclaration.getClassSymbol());
            TreeFilter.fieldsIn(classDeclaration.getEnclosedElements()).forEach(this::acceptTree);
        }
    }

    private static final Set<String> CONSTRUCTOR_ANNOTATIONS = Set.of(
            "lombok.NoArgsConstructor", "lombok.RequiredArgsConstructor", "lombok.AllArgsConstructor", "lombok.Value");

    /**
     * Before the handlers run: notes which final fields have an initializer (a constructor does not take them), and
     * takes away the default constructor that the compiler made when the class has none, if Lombok makes the
     * constructor of the class: a class with a constructor has no default one.
     */
    private void prepareClass(final ClassDeclaration classDeclaration) {
        final var classSymbol = (ClassSymbol) classDeclaration.getClassSymbol();
        final var initialized = new HashSet<String>();
        final var isValue = classSymbol.getAnnotationMirrors().stream()
                .anyMatch(annotation -> "lombok.Value".equals(annotation.getAnnotationType().asTypeElement().getQualifiedName()));
        TreeFilter.fieldsIn(classDeclaration.getEnclosedElements()).forEach(field -> {
            // the fields of a @Value class are final
            if (field.getValue() != null
                    && (isValue || field.hasFlag(io.github.potjerodekool.nabu.lang.Flags.FINAL))
                    && !field.hasFlag(io.github.potjerodekool.nabu.lang.Flags.STATIC)) {
                initialized.add(field.getName().getName());
            }
        });
        LombokMembers.of(context).setInitializedFinals(classSymbol, initialized);

        final var names = classSymbol.getAnnotationMirrors().stream()
                .map(annotation -> annotation.getAnnotationType().asTypeElement().getQualifiedName())
                .toList();
        final var makesConstructor = names.stream().anyMatch(CONSTRUCTOR_ANNOTATIONS::contains)
                || (names.contains("lombok.Data") && ElementFilter.fieldsIn(classSymbol.getEnclosedElements()).stream()
                .anyMatch(field -> (field.isFinal() || field.getAnnotationMirrors().stream().anyMatch(mirror ->
                                "lombok.NonNull".equals(mirror.getAnnotationType().asTypeElement().getQualifiedName())))
                        && !field.hasFlag(io.github.potjerodekool.nabu.lang.Flags.STATIC)
                        && !initialized.contains(field.getSimpleName())));
        if (!makesConstructor) {
            return;
        }

        final var constructors = TreeFilter.constructorsIn(classDeclaration.getEnclosedElements());
        // the default constructor of the compiler has no position in the source
        final var implicit = constructors.stream()
                .filter(constructor -> constructor.getLineNumber() < 0 && constructor.getParameters().isEmpty())
                .toList();
        if (implicit.size() == constructors.size() && classDeclaration instanceof CClassDeclaration declaration) {
            // the tree stays until the lowering phase (see LombokMembers.setImplicitConstructor): the resolver needs
            // it, and it needs the enclosing class of its symbol, which is no member of the class any more
            implicit.forEach(constructor -> {
                LombokMembers.of(context).setImplicitConstructor(classSymbol, constructor);
                if (constructor.getMethodSymbol() instanceof Symbol symbol) {
                    classSymbol.removeEnclosedElement(symbol);
                    symbol.setEnclosingElement(classSymbol);
                }
            });
        }
    }

    private void processFields(final ClassDeclaration classDeclaration, final ClassSymbol classSymbol) {
        // the handlers add members to the class: walk a copy
        new ArrayList<>(ElementFilter.fieldsIn(classSymbol.getEnclosedElements())).forEach(field -> {
            if (field.hasFlag(io.github.potjerodekool.nabu.lang.Flags.STATIC)
                    || !(field instanceof VariableSymbol variable)) {
                return;
            }
            variable.getAnnotationMirrors().forEach(annotation -> {
                final var annotationName = annotation.getAnnotationType().asTypeElement().getQualifiedName();
                if (annotationName.startsWith("lombok.")) {
                    final var handler = this.handlerMap.get(annotationName);
                    if (handler != null) {
                        final var before = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
                        before.addAll(classSymbol.getEnclosedElements());
                        handler.handle(variable, classSymbol);
                        final var fieldTree = TreeFilter.fieldsIn(classDeclaration.getEnclosedElements()).stream()
                                .filter(tree -> tree.getName().getName().equals(variable.getSimpleName()))
                                .findFirst().orElse(null);
                        if (fieldTree != null) {
                            onAnnotations(classSymbol, before, annotationTree(fieldTree.getAnnotations(), annotationName));
                        }
                    }
                }
            });
        });
    }

    private static io.github.potjerodekool.nabu.tree.expression.AnnotationTree annotationTree(
            final List<? extends io.github.potjerodekool.nabu.tree.expression.AnnotationTree> annotations,
            final String qualifiedName) {
        final var simple = qualifiedName.substring(qualifiedName.lastIndexOf('.') + 1);
        return annotations.stream()
                .filter(annotation -> {
                    final var name = annotation.getName().toString();
                    return name.equals(qualifiedName) || name.equals(simple);
                })
                .findFirst().orElse(null);
    }

    /**
     * {@code onConstructor_}, {@code onMethod_} and {@code onParam_} (or {@code onX = @__({...})}) of a Lombok
     * annotation: the annotations are put on the members that the handler just added, and on their parameters.
     */
    private void onAnnotations(final ClassSymbol classSymbol,
                               final java.util.Set<Object> before,
                               final io.github.potjerodekool.nabu.tree.expression.AnnotationTree tree) {
        if (tree == null || annotationResolver == null) {
            return;
        }
        for (final var element : List.copyOf(classSymbol.getEnclosedElements())) {
            if (before.contains(element) || !(element instanceof Symbol symbol)
                    || !(element instanceof io.github.potjerodekool.nabu.lang.model.element.ExecutableElement executable)) {
                continue;
            }
            final var key = element.getKind() == io.github.potjerodekool.nabu.lang.model.element.ElementKind.CONSTRUCTOR
                    ? "onConstructor" : "onMethod";
            addAnnotations(symbol, onTrees(tree, key));
            for (final var parameter : executable.getParameters()) {
                if (parameter instanceof Symbol parameterSymbol) {
                    addAnnotations(parameterSymbol, onTrees(tree, "onParam"));
                }
            }
        }
    }

    private void addAnnotations(final Symbol symbol,
                                final List<io.github.potjerodekool.nabu.tree.expression.AnnotationTree> trees) {
        if (trees.isEmpty()) {
            return;
        }
        final var all = new ArrayList<io.github.potjerodekool.nabu.lang.model.element.AnnotationMirror>(symbol.getAnnotationMirrors());
        for (final var tree : trees) {
            all.add(annotationResolver.apply(tree));
        }
        symbol.setAnnotations(all);
    }

    private List<io.github.potjerodekool.nabu.tree.expression.AnnotationTree> onTrees(
            final io.github.potjerodekool.nabu.tree.expression.AnnotationTree annotation,
            final String key) {
        return LombokMembers.of(context).onAnnotations(annotation).getOrDefault(key, List.of());
    }

    private void processClass(final ClassDeclaration classDeclaration,
                              final ClassSymbol classSymbol) {
        classSymbol.getAnnotationMirrors().forEach(annotation -> {
            final var annotationClass = annotation.getAnnotationType().asTypeElement();
            final var annotationName = annotationClass.getQualifiedName();

            if (annotationName.startsWith("lombok.")) {
                final var handler = this.handlerMap.get(annotationName);

                if (handler != null) {
                    final var before = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>());
                    before.addAll(classSymbol.getEnclosedElements());
                    handler.handle(classSymbol);
                    handler.handle(classDeclaration, classSymbol);
                    onAnnotations(classSymbol, before, annotationTree(classDeclaration.getModifiers().getAnnotations(), annotationName));
                }
            }
        });
    }

}

enum DetectionState {
    RESOLVE,
    FOUND,
    NOT_FOUND
}