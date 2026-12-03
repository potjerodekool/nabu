package io.github.potjerodekool.tools.model;

import java.util.List;

/**
 * The {@code [native]} table of a module.
 *
 * @param aot     the ahead-of-time step to run before the native build: {@code "spring"} (Spring Boot's AOT processor) or null for none
 * @param exclude prefixes of class names that the native build treats as not on the class path
 * @param options other options for {@code nabu native-image}, put before the options on the command line
 * @param removeServices service interfaces whose {@code META-INF/services} entry is taken out of the jars of the native class path (a copy is made;
 *                       the jar in the repository is not changed): a service that cannot work in a native image, such as Hibernate's ByteBuddy provider
 */
public record NativeSettings(String aot, List<String> exclude, List<String> options, List<String> removeServices) {

    public static final NativeSettings NONE = new NativeSettings(null, List.of(), List.of(), List.of());
}
