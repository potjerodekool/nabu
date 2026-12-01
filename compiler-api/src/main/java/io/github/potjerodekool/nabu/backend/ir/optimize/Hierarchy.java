package io.github.potjerodekool.nabu.backend.ir.optimize;

import io.github.potjerodekool.nabu.backend.ir.IRFunction;
import io.github.potjerodekool.nabu.backend.ir.IRModule;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The class hierarchy of the program (closed world: a native image has no other classes), to tell whether a virtual or
 * interface call can reach another body than the one of the function it names. Conservative: a method counts as
 * overridden when any subtype has a function of the same member name (overloads share one IR name), and everything
 * counts as overridden when the hierarchy of a module is not known.
 */
public final class Hierarchy {

    private final Map<String, List<String>> subtypes = new HashMap<>();
    private final Map<String, String> ownerOf = new HashMap<>();
    private final Map<String, Set<String>> membersOf = new HashMap<>();
    private boolean unknown;

    public Hierarchy(final Iterable<IRModule> modules) {
        for (final IRModule m : modules) {
            final Set<String> members = membersOf.computeIfAbsent(m.name, k -> new HashSet<>());
            for (final IRFunction f : m.functions()) {
                ownerOf.put(f.name, m.name);
                if (f.name.startsWith(m.name + "_")) {
                    members.add(f.name.substring(m.name.length()));
                }
            }
            link(m.superType(), m.name);
            if (m.interfaces() != null) {
                for (final IRType i : m.interfaces()) {
                    link(i, m.name);
                }
            }
        }
    }

    private void link(final IRType superType, final String sub) {
        if (superType == null) {
            return;
        }
        final String name = nameOf(superType);
        if (name == null) {
            unknown = true;
            return;
        }
        subtypes.computeIfAbsent(name, k -> new ArrayList<>()).add(sub);
    }

    private static String nameOf(final IRType type) {
        if (type instanceof IRType.Ptr p && p.jvmDescriptor() != null) {
            final String d = p.jvmDescriptor();
            if (d.length() > 2 && d.charAt(0) == 'L' && d.endsWith(";")) {
                return d.substring(1, d.length() - 1).replace('/', '.');
            }
        }
        return null;
    }

    /** Whether a virtual or interface call of {@code function} can reach the body of another function. */
    public boolean mayBeOverridden(final String function) {
        if (unknown) {
            return true;
        }
        final String owner = ownerOf.get(function);
        if (owner == null || !function.startsWith(owner + "_")) {
            return true;
        }
        final String member = function.substring(owner.length());
        final Set<String> seen = new HashSet<>();
        final ArrayDeque<String> todo = new ArrayDeque<>(subtypes.getOrDefault(owner, List.of()));
        while (!todo.isEmpty()) {
            final String sub = todo.poll();
            if (!seen.add(sub)) {
                continue;
            }
            final Set<String> members = membersOf.get(sub);
            if (members != null && members.contains(member)) {
                return true;
            }
            todo.addAll(subtypes.getOrDefault(sub, List.of()));
        }
        return false;
    }
}
