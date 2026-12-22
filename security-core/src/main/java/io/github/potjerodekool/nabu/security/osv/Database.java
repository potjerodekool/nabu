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
                final var list = byPackage.computeIfAbsent(affected.name(), k -> new ArrayList<>());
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

    public List<Advisory> forPackage(final String name) {
        return byPackage.getOrDefault(name, List.of());
    }
}
