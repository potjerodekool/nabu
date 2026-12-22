package io.github.potjerodekool.nabu.security.sbom;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * What is inside a native executable that is not in {@code nabu.lock}: the C runtime of Nabu, the libraries that the linker of the
 * build machine links in, and the JDK classes that are compiled in. The versions of the last two are not recorded anywhere, so they are
 * marked incomplete (see {@code THIRD-PARTY-NOTICES.md} for what was checked by hand).
 */
final class NativeComponents {

    private NativeComponents() {
    }

    static List<Component> of(final String nabuVersion, final String platform) {
        final var result = new ArrayList<Component>();
        result.add(component("nabu-runtime", nabuVersion, null, null, "the C runtime of Nabu (garbage collector interface, threads, "
                + "exceptions), compiled into every executable", "nabu"));
        result.add(component("openjdk-class-library", null, null,
                "the JDK classes that are compiled into the executable come from the JDK of the build; its version is not in nabu.lock",
                "the reachable classes of java.base and other JDK modules", "jdk"));
        result.add(component("libgc", null, "Boehm-Demers-Weiser GC license",
                "the Boehm collector is linked in from the toolchain of the build machine; its version is not recorded (8.2.12 in the build "
                        + "that THIRD-PARTY-NOTICES.md checked)", "garbage collector", "toolchain"));
        result.add(component("libgcc", null, "GPL-3.0 with the GCC Runtime Library Exception",
                "linked in from the toolchain of the build machine; its version is not recorded", "compiler support library", "toolchain"));
        if (platform.toLowerCase(Locale.ROOT).contains("windows")) {
            result.add(component("libwinpthread", null, "MinGW-w64 winpthreads license",
                    "linked in from the MinGW-w64 toolchain on Windows; its version is not recorded", "threads", "toolchain"));
        }
        return result;
    }

    private static Component component(final String name, final String version, final String license, final String incomplete,
                                       final String what, final String origin) {
        final var properties = new LinkedHashMap<String, String>();
        properties.put("nabu:origin", origin);
        properties.put("nabu:what", what);
        properties.put("nabu:linked-into", "native executable");
        return new Component("library", "native:" + name, null, name, version,
                "pkg:generic/" + name + (version == null ? "" : "@" + version), null, "required", license, incomplete, properties);
    }
}
