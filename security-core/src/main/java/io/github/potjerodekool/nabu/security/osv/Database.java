package io.github.potjerodekool.nabu.security.osv;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The advisories in memory, by package name ({@code group:artifact}), and the state. */
public final class Database {

    private final DatabaseState state;
    private final Map<String, List<Advisory>> byPackage = new HashMap<>();
    private int count;

    public Database(final DatabaseState state, final List<Advisory> advisories) {
        this.state = state;
        for (final var advisory : advisories) {
            count++;
            for (final var affected : advisory.affected()) {
                final var list = byPackage.computeIfAbsent(key(Ecosystem.ofSource(advisory.source()), affected.name()), k -> new ArrayList<>());
                if (!list.contains(advisory)) {
                    list.add(advisory);
                }
            }
        }
    }

    public DatabaseState state() {
        return state;
    }

    public int size() {
        return count;
    }

    /** The advisories of a Maven package. */
    public List<Advisory> forPackage(final String name) {
        return forPackage(Ecosystem.MAVEN, name);
    }

    public List<Advisory> forPackage(final Ecosystem ecosystem, final String name) {
        return byPackage.getOrDefault(key(ecosystem, name), List.of());
    }

    /** Whether the data of this ecosystem is part of this database. */
    public boolean has(final Ecosystem ecosystem) {
        return state.sources().stream().anyMatch(s -> Ecosystem.ofSource(s.name()) == ecosystem);
    }

    private static String key(final Ecosystem ecosystem, final String name) {
        return ecosystem.name() + " " + name;
    }
}
