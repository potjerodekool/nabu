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
    private final Map<String, String> superOf = new HashMap<>();
    private final Set<String> instantiated = new HashSet<>();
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
            for (final var b : m.functions().stream().filter(f -> !f.isExternal()).flatMap(f -> f.blocks().stream()).toList()) {
                for (final var in : b.instructions()) {
                    if (in instanceof io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction.HeapAlloc ha) {
                        final String c = nameOf(ha.allocType());
                        if (c != null) instantiated.add(c);
                    }
                }
            }
            if (m.superType() != null && nameOf(m.superType()) != null) superOf.put(m.name, nameOf(m.superType()));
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

    /**
     * The functions that a call of {@code function} can reach when only the classes that the program instantiates
     * (some HeapAlloc names them) can be the receiver: for each such subtype the function of the member in the class
     * or its nearest superclass, or {@code "?"} when it has none (inherited from an interface, or the C runtime).
     * Classes that only the runtime creates (reflection) are not seen: a lower bound.
     */
    public Set<String> instantiatedTargets(final String function) {
        final String owner = ownerOf.get(function);
        final Set<String> targets = new java.util.TreeSet<>();
        if (owner == null || !function.startsWith(owner + "_")) {
            targets.add("?");
            return targets;
        }
        final String member = function.substring(owner.length());
        final Set<String> seen = new HashSet<>();
        final ArrayDeque<String> todo = new ArrayDeque<>();
        todo.add(owner);
        while (!todo.isEmpty()) {
            final String sub = todo.poll();
            if (!seen.add(sub)) continue;
            if (instantiated.contains(sub)) {
                String c = sub;
                String found = null;
                while (c != null && found == null) {
                    final Set<String> members = membersOf.get(c);
                    if (members != null && members.contains(member)) found = c + member;
                    c = superOf.get(c);
                }
                targets.add(found == null ? "?" : found);
            }
            todo.addAll(subtypes.getOrDefault(sub, List.of()));
        }
        return targets;
    }

    /**
     * The name of the function that a virtual call of {@code function} reaches on an object of exactly class {@code cls}:
     * the member in the class or its nearest superclass, or null when there is none (inherited from an interface or
     * implemented by the C runtime).
     */
    public String resolveIn(final String cls, final String function) {
        final String owner = ownerOf.get(function);
        if (owner == null || !function.startsWith(owner + "_")) return null;
        final String member = function.substring(owner.length());
        String c = cls;
        while (c != null) {
            final Set<String> members = membersOf.get(c);
            if (members != null && members.contains(member)) return c + member;
            c = superOf.get(c);
        }
        return null;
    }
}
