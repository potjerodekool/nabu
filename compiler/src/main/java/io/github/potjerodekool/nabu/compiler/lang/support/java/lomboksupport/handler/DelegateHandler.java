package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.Symbol;
import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.VariableSymbol;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokMembers;
import io.github.potjerodekool.nabu.lang.Flags;
import io.github.potjerodekool.nabu.lang.model.element.AnnotationValue;
import io.github.potjerodekool.nabu.lang.model.element.ElementFilter;
import io.github.potjerodekool.nabu.lang.model.element.ElementKind;
import io.github.potjerodekool.nabu.lang.model.element.ExecutableElement;
import io.github.potjerodekool.nabu.lang.model.element.TypeElement;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.type.DeclaredType;
import io.github.potjerodekool.nabu.type.ExecutableType;
import io.github.potjerodekool.nabu.type.TypeMirror;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code @Delegate} on a field: the class gets a method for each public instance method of the type of the field (and
 * of its supertypes, other than {@code Object}) that forwards the call to the field. {@code types} limits the methods
 * to those of the given types, {@code excludes} leaves the methods of the given types out. Methods with type
 * parameters of their own are skipped, and so are methods that the class has.
 */
public class DelegateHandler extends AbstractAnnotationHandler {

    private final CompilerContext compilerContext;

    public DelegateHandler(final CompilerContext compilerContext) {
        this.compilerContext = compilerContext;
    }

    @Override
    public String getAnnotationName() {
        return "lombok.experimental.Delegate";
    }

    @Override
    public void handle(final VariableSymbol field,
                       final ClassSymbol classSymbol) {
        if (!(field.asType() instanceof DeclaredType fieldType) || fieldType.asTypeElement() == null) {
            return;
        }
        final var types = compilerContext.getTypes();
        final var restrict = typesOption(field, "types");
        final var excluded = typesOption(field, "excludes");

        // the methods by name and parameter types: the first (most specific) one wins
        final var candidates = new LinkedHashMap<String, ExecutableElement>();
        collect(fieldType.asTypeElement(), restrict, excluded, candidates, new ArrayList<>(), types.getObjectType());

        for (final var original : candidates.values()) {
            if (!(types.asMemberOf(fieldType, original) instanceof ExecutableType member)) {
                continue;
            }
            final var parameterTypes = member.getParameterTypes();
            final boolean exists = ElementFilter.methodsIn(LombokAccessUtils.declared(classSymbol)).stream()
                    .anyMatch(method -> method.getSimpleName().equals(original.getSimpleName())
                            && method.getParameters().size() == parameterTypes.size()
                            && sameParameters(method, parameterTypes));
            if (exists) {
                continue;
            }
            final var builders = compilerContext.getElementBuilders();
            final var parameters = new ArrayList<io.github.potjerodekool.nabu.lang.model.element.VariableElement>();
            for (int i = 0; i < parameterTypes.size(); i++) {
                parameters.add((io.github.potjerodekool.nabu.lang.model.element.VariableElement) builders.variableElementBuilder()
                        .kind(ElementKind.PARAMETER)
                        .simpleName("p$" + i)
                        .type(parameterTypes.get(i))
                        .build());
            }
            final var method = (Symbol) builders.executableElementBuilder()
                    .kind(ElementKind.METHOD)
                    .simpleName(original.getSimpleName())
                    .returnType(member.getReturnType())
                    .flags(Flags.PUBLIC)
                    .typeParameters(new ArrayList<>(original.getTypeParameters()))
                    .parameters(parameters)
                    .build();
            classSymbol.addEnclosedElement(method);
            final var registry = LombokMembers.of(compilerContext);
            registry.register((ExecutableElement) method, new LombokMembers.Member(LombokMembers.Kind.DELEGATE, List.of(field)));
            registry.setDelegateTarget((ExecutableElement) method, original);
        }
    }

    private boolean sameParameters(final ExecutableElement method, final List<? extends TypeMirror> parameterTypes) {
        final var types = compilerContext.getTypes();
        for (int i = 0; i < parameterTypes.size(); i++) {
            if (!types.isSameType(types.erasure(method.getParameters().get(i).asType()), types.erasure(parameterTypes.get(i)))) {
                return false;
            }
        }
        return true;
    }

    private void collect(final TypeElement type,
                         final List<TypeElement> restrict,
                         final List<TypeElement> excluded,
                         final Map<String, ExecutableElement> into,
                         final List<TypeElement> seen,
                         final TypeMirror objectType) {
        if (type == null || seen.contains(type) || "java.lang.Object".equals(type.getQualifiedName())) {
            return;
        }
        seen.add(type);
        final boolean taken = (restrict.isEmpty() || restrict.stream().anyMatch(r -> r.getQualifiedName().equals(type.getQualifiedName())))
                && excluded.stream().noneMatch(e -> e.getQualifiedName().equals(type.getQualifiedName()));
        if (taken) {
            for (final var method : ElementFilter.methodsIn(LombokAccessUtils.declared(type))) {
                final boolean visible = method.getFlags() == (method.getFlags() & ~Flags.PRIVATE)
                        && !method.hasFlag(Flags.STATIC)
                        && (method.hasFlag(Flags.PUBLIC) || type.getKind().isInterface())
                        ;
                if (visible) {
                    final var key = method.getSimpleName() + "/" + method.getParameters().stream()
                            .map(parameter -> String.valueOf(compilerContext.getTypes().erasure(parameter.asType())))
                            .toList();
                    into.putIfAbsent(key, method);
                }
            }
        }
        if (type.getSuperclass() instanceof DeclaredType superclass) {
            collect(superclass.asTypeElement(), restrict, excluded, into, seen, objectType);
        }
        for (final var inherited : type.getInterfaces()) {
            if (inherited instanceof DeclaredType declared) {
                collect(declared.asTypeElement(), restrict, excluded, into, seen, objectType);
            }
        }
    }

    private List<TypeElement> typesOption(final VariableSymbol field, final String key) {
        final var result = new ArrayList<TypeElement>();
        for (final var mirror : field.getAnnotationMirrors()) {
            if (mirror.getAnnotationType().asTypeElement() == null
                    || !getAnnotationName().equals(mirror.getAnnotationType().asTypeElement().getQualifiedName())) {
                continue;
            }
            for (final var entry : mirror.getElementValues().entrySet()) {
                if (key.equals(entry.getKey().getSimpleName())) {
                    final Object value = entry.getValue().getValue();
                    for (final var item : value instanceof List<?> list ? list : List.of(value)) {
                        final Object inner = item instanceof AnnotationValue annotationValue ? annotationValue.getValue() : item;
                        if (inner instanceof DeclaredType declared && declared.asTypeElement() != null) {
                            result.add(declared.asTypeElement());
                        }
                    }
                }
            }
        }
        return result;
    }
}
