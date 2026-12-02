package io.github.potjerodekool.nabu.backend.ir.optimize;

import io.github.potjerodekool.nabu.backend.ir.CallKind;
import io.github.potjerodekool.nabu.backend.ir.IRBasicBlock;
import io.github.potjerodekool.nabu.backend.ir.IRFunction;
import io.github.potjerodekool.nabu.backend.ir.IRModule;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import io.github.potjerodekool.nabu.backend.ir.values.IRValue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Whole-program, flow-insensitive type-flow analysis (a variable type analysis): for every value, field, parameter and
 * return the set of exact classes that an object there can have. Seeds are the allocations; classes flow along copies,
 * stores and loads of slots and fields, phis, and calls. A virtual or interface call is bound to the targets that its
 * receiver classes select (so the analysis finds more calls as it learns more classes). A set that grows past
 * {@link #CAP} classes, and everything that comes out of unknown code, is TOP ({@code "*"}).
 *
 * <p>Fields are keyed by name alone (the owner type in the IR is the static type of the receiver, which differs between
 * the store and the load of one field): a lower precision that stays sound. Classes that only the runtime creates
 * (reflection, proxies) are not seen, as in {@link Hierarchy#instantiatedTargets}: a consumer must guard its
 * assumption at run time.
 */
public final class TypeFlow {

    static final int CAP = 8;
    static final String TOP = "*";

    private final Hierarchy hierarchy;
    private final Map<String, IRFunction> callees;
    private final Map<String, Set<String>> sets = new HashMap<>();
    private final Map<String, List<String>> edges = new HashMap<>();
    private final ArrayDeque<String> work = new ArrayDeque<>();
    private final List<Site> sites = new ArrayList<>();
    private final Set<String> bound = new HashSet<>();
    private boolean grew;

    private record Site(IRFunction in, IRInstruction.Call call) {}

    public TypeFlow(final Iterable<IRModule> modules, final Map<String, IRFunction> callees, final Hierarchy hierarchy) {
        this.callees = callees;
        this.hierarchy = hierarchy;
        for (final IRModule m : modules) {
            for (final IRFunction f : m.functions()) {
                if (!f.isExternal()) scan(f);
            }
        }
        solve();
    }

    /** The classes the argument {@code index} of a call can have, sorted; {@code ["*"]} for TOP, empty when none is seen. */
    public Set<String> argClasses(final IRFunction in, final IRInstruction.Call call, final int index) {
        if (index >= call.args().size()) return Set.of(TOP);
        final String n = node(in, call.args().get(index));
        if (n == null) return Set.of(TOP);
        return new TreeSet<>(sets.getOrDefault(n, Set.of()));
    }

    private static String nameOf(final IRValue v) {
        if (v instanceof IRValue.Temp t) return t.name();
        if (v instanceof IRValue.Named n) return n.name();
        return null;
    }

    private static String node(final IRFunction f, final IRValue v) {
        final String n = nameOf(v);
        return n == null ? null : f.name + "|" + n;
    }

    private static String fieldNode(final IRValue ptr) {
        if (ptr instanceof IRValue.Values vs && vs.values().size() == 2 && vs.values().get(1) instanceof IRValue.Named fn) {
            return "F|" + fn.name();
        }
        return null;
    }

    private static String classOf(final IRType type) {
        if (type instanceof IRType.Ptr p && p.jvmDescriptor() != null) {
            final String d = p.jvmDescriptor();
            if (d.length() > 2 && d.charAt(0) == 'L' && d.endsWith(";")) return d.substring(1, d.length() - 1).replace('/', '.');
        }
        return null;
    }

    private void seed(final String node, final String cls) {
        if (node == null) return;
        final Set<String> s = sets.computeIfAbsent(node, k -> new HashSet<>());
        if (s.contains(TOP)) return;
        if (cls.equals(TOP) || s.size() >= CAP) {
            s.clear();
            s.add(TOP);
        } else if (!s.add(cls)) {
            return;
        }
        grew = true;
        work.add(node);
    }

    private void copy(final String from, final String to) {
        if (from == null || to == null || from.equals(to)) return;
        edges.computeIfAbsent(from, k -> new ArrayList<>()).add(to);
        final Set<String> s = sets.get(from);
        if (s != null) {
            for (final String c : new ArrayList<>(s)) seed(to, c);
        }
        grew = true;
    }

    private void scan(final IRFunction f) {
        for (final IRBasicBlock b : f.blocks()) {
            for (final IRInstruction in : b.instructions()) {
                final String res = in.result() == null ? null : node(f, in.result());
                switch (in) {
                    case IRInstruction.HeapAlloc ha -> {
                        final String c = classOf(ha.allocType());
                        seed(res, c == null ? TOP : c);
                    }
                    case IRInstruction.StackAlloc sa -> {
                        final String c = classOf(sa.allocType());
                        seed(res, c == null ? TOP : c);
                    }
                    case IRInstruction.Cast c -> copy(node(f, c.source()), res);
                    case IRInstruction.Move m -> copy(node(f, m.value()), res);
                    case IRInstruction.Phi p -> {
                        for (final var inc : p.incomingValues()) copy(node(f, inc.value()), res);
                    }
                    case IRInstruction.BinaryOp bo -> {
                        if (bo.op() == IRInstruction.BinaryOp.Op.ADD || bo.op() == IRInstruction.BinaryOp.Op.SUB) {
                            copy(node(f, bo.left()), res);
                        }
                    }
                    case IRInstruction.Alloca a -> { }
                    case IRInstruction.Load ld -> {
                        final String fn = fieldNode(ld.ptr());
                        if (fn != null) copy(fn, res);
                        else if (ld.ptr() instanceof IRValue.Temp) copy(node(f, ld.ptr()), res); // a slot
                        else seed(res, TOP);
                    }
                    case IRInstruction.Store st -> {
                        final String fn = fieldNode(st.ptr());
                        if (fn != null) copy(node(f, st.value()), fn);
                        else if (st.ptr() instanceof IRValue.Temp) copy(node(f, st.value()), node(f, st.ptr()));
                    }
                    case IRInstruction.ArrayLoad al -> copy("A|*", res);
                    case IRInstruction.ArrayStore as -> copy(node(f, as.value()), "A|*");
                    case IRInstruction.Return r -> {
                        if (r.value() != null) copy(node(f, r.value()), "R|" + f.name);
                    }
                    case IRInstruction.Call c -> {
                        sites.add(new Site(f, c));
                    }
                    case IRInstruction.IndirectCall ic -> seed(res, TOP);
                    default -> {
                        if (res != null && !(in instanceof IRInstruction.InstanceOf) && !(in instanceof IRInstruction.ArrayLength)) {
                            seed(res, TOP);
                        }
                    }
                }
            }
        }
    }

    private void propagate() {
        while (!work.isEmpty()) {
            final String n = work.poll();
            final List<String> out = edges.get(n);
            if (out == null) continue;
            final Set<String> s = sets.get(n);
            for (final String to : out) {
                for (final String c : new ArrayList<>(s)) seed(to, c);
            }
        }
    }

    private void bind(final Site site, final IRFunction target, final String receiverClass) {
        final IRInstruction.Call c = site.call();
        final String key = System.identityHashCode(c) + ">" + target.name + System.identityHashCode(target);
        final boolean first = bound.add(key);
        if (receiverClass != null && !c.args().isEmpty() && !target.params.isEmpty()) {
            seed(target.name + "|" + nameOf(target.params.get(0)), receiverClass);
        }
        if (!first) return;
        final List<IRValue> args = c.args();
        final int shift = args.size() == target.params.size() ? 0 : args.size() + 1 == target.params.size() ? 1 : -1;
        if (shift < 0) {
            for (final IRValue p : target.params) seed(target.name + "|" + nameOf(p), TOP);
        } else {
            for (int i = 0; i < args.size(); i++) {
                if (receiverClass != null && i == 0 && shift == 0) continue; // the receiver gets its exact class above
                copy(node(site.in(), args.get(i)), target.name + "|" + nameOf(target.params.get(i + shift)));
            }
            if (shift == 1) seed(target.name + "|" + nameOf(target.params.get(0)), TOP);
        }
        if (c.result() != null) copy("R|" + target.name, node(site.in(), c.result()));
    }

    private void solve() {
        propagate();
        boolean progress = true;
        int rounds = 0;
        while (progress && rounds++ < 40) {
            grew = false;
            for (final Site site : sites) {
                final IRInstruction.Call c = site.call();
                final String res = c.result() == null ? null : node(site.in(), c.result());
                final boolean virtual = c.callKind() == CallKind.VIRTUAL || c.callKind() == CallKind.INTERFACE;
                if (!virtual) {
                    final IRFunction target = CalleeMap.resolve(callees, c);
                    if (target == null || target.isExternal()) seed(res, TOP);
                    else bind(site, target, null);
                    continue;
                }
                final String recv = c.args().isEmpty() ? null : node(site.in(), c.args().get(0));
                final Set<String> rs = recv == null ? null : sets.get(recv);
                if (rs == null) continue; // no class has reached the receiver yet
                for (final String cls : new ArrayList<>(rs)) {
                    if (cls.equals(TOP)) {
                        seed(res, TOP);
                        continue;
                    }
                    final String name = hierarchy.resolveIn(cls, c.function());
                    IRFunction target = null;
                    if (name != null) {
                        target = callees.get(name);
                        if (target == null) {
                            target = CalleeMap.resolve(callees, new IRInstruction.Call(c.callKind(), c.returnType(), c.paramTypes(),
                                    c.result(), name, c.args(), c.location()));
                        }
                    }
                    if (target == null || target.isExternal()) seed(res, TOP);
                    else bind(site, target, cls);
                }
            }
            propagate();
            progress = grew;
        }
        if (progress) { // did not settle: give up on everything that could still change
            for (final String n : new ArrayList<>(sets.keySet())) seed(n, TOP);
        }
    }
}
