package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport;

import io.github.potjerodekool.nabu.compiler.impl.CompilerContextImpl;
import io.github.potjerodekool.nabu.lang.model.element.ExecutableElement;
import io.github.potjerodekool.nabu.lang.model.element.VariableElement;
import io.github.potjerodekool.nabu.tools.CompilerContext;

import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The members that the Lombok handlers add to a class as symbols. The handlers only make the members known to the
 * type checker (a call to {@code getName()} resolves); the code generator of the lowering phase
 * ({@code LombokCodeGenerator}) uses this registry to give each of them a body, so that the class file has them.
 */
public final class LombokMembers {

    public enum Kind {
        /** {@code return this.field;} */
        GETTER,
        /** {@code this.field = parameter;} */
        SETTER,
        /** {@code super(); this.field = parameter; ...} for each field, in the order of the parameters */
        CONSTRUCTOR,
        /** {@code return new C(this.a, ..., parameter, ...);}: the constructor of all fields, with this one replaced */
        WITH,
        /** {@code return new C(parameters);}: the static factory of {@code staticName} */
        STATIC_FACTORY,
        /** {@code super(); this.field = 0/false/null;} for each field: {@code @NoArgsConstructor(force = true)} */
        FORCED_CONSTRUCTOR,
        /** {@code return this.field.method(parameters);}: a method of {@code @Delegate} */
        DELEGATE
    }

    /** A generated member and the fields it reads or assigns. */
    public record Member(Kind kind, List<VariableElement> fields) {
    }

    private final Map<ExecutableElement, Member> members = new IdentityHashMap<>();
    private final Map<Object, Map<String, List<io.github.potjerodekool.nabu.tree.expression.AnnotationTree>>> onAnnotations = new IdentityHashMap<>();

    /**
     * The {@code onMethod_}, {@code onConstructor_} and {@code onParam_} arguments of a Lombok annotation, taken out of
     * the annotation when the file is parsed (the annotation type has no such element: the resolver would reject them).
     */
    public void setOnAnnotations(final Object annotationTree,
                                 final Map<String, List<io.github.potjerodekool.nabu.tree.expression.AnnotationTree>> annotations) {
        onAnnotations.put(annotationTree, annotations);
    }

    public Map<String, List<io.github.potjerodekool.nabu.tree.expression.AnnotationTree>> onAnnotations(final Object annotationTree) {
        return onAnnotations.getOrDefault(annotationTree, Map.of());
    }

    private final Map<ExecutableElement, ExecutableElement> delegateTargets = new IdentityHashMap<>();

    /** The method of the delegate type that a generated {@code @Delegate} method calls. */
    public void setDelegateTarget(final ExecutableElement generated, final ExecutableElement original) {
        delegateTargets.put(generated, original);
    }

    public ExecutableElement delegateTarget(final ExecutableElement generated) {
        return delegateTargets.get(generated);
    }

    private final Map<Object, Set<String>> initializedFinals = new IdentityHashMap<>();
    private final Map<Object, io.github.potjerodekool.nabu.tree.element.Function> implicitConstructors = new IdentityHashMap<>();

    /**
     * The default constructor that the compiler made for a class whose constructors Lombok makes: its symbol is gone,
     * but its tree stays until the lowering phase. Its body has {@code super();} and the field initializers and the
     * instance initializers (resolved like the rest of the class), which the constructors of Lombok start with.
     */
    public void setImplicitConstructor(final Object classSymbol,
                                       final io.github.potjerodekool.nabu.tree.element.Function constructor) {
        implicitConstructors.put(classSymbol, constructor);
    }

    public io.github.potjerodekool.nabu.tree.element.Function implicitConstructor(final Object classSymbol) {
        return implicitConstructors.get(classSymbol);
    }

    /** The registry of a compilation (it lives in the compiler context); a context of another kind gets a loose one. */
    public static LombokMembers of(final CompilerContext context) {
        if (context instanceof CompilerContextImpl impl) {
            var members = impl.get(LombokMembers.class);
            if (members == null) {
                members = new LombokMembers();
                impl.put(LombokMembers.class, members);
            }
            return members;
        }
        return new LombokMembers();
    }

    public void register(final ExecutableElement method,
                         final Member member) {
        members.put(method, member);
    }

    public Member find(final ExecutableElement method) {
        return members.get(method);
    }

    /** The names of the final fields of {@code classSymbol} that have an initializer: a constructor does not take them. */
    public void setInitializedFinals(final Object classSymbol,
                                     final Set<String> names) {
        initializedFinals.put(classSymbol, new HashSet<>(names));
    }

    public boolean isInitializedFinal(final Object classSymbol,
                                      final String fieldName) {
        return initializedFinals.getOrDefault(classSymbol, Collections.emptySet()).contains(fieldName);
    }
}
