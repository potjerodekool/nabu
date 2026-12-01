package io.github.potjerodekool.nabu.backend.ir.optimize;

import io.github.potjerodekool.nabu.backend.ir.CallKind;
import io.github.potjerodekool.nabu.backend.ir.IRBasicBlock;
import io.github.potjerodekool.nabu.backend.ir.IRFunction;
import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.types.IRType;
import io.github.potjerodekool.nabu.backend.ir.values.IRValue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Guarded devirtualization with duplication of the code behind the call (opt-in, {@code -Dnabu.speculate=true}).
 *
 * <p>{@code list.iterator()} on a {@code List}, {@code Collection} or {@code Iterable} reaches one of many classes, so
 * the iterator cannot be inlined, and an iterator that is not inlined is a heap object. Here the block is cut at the
 * call: {@code if (receiver instanceof ArrayList) fast else slow}. Both halves are the rest of the function: the
 * slow one is a copy of everything that can be reached from the call, with new names, and keeps the interface call;
 * the fast one calls {@code ArrayList.iterator} directly, so that the inliner and the escape analysis see the
 * iterator and the calls on it in code where its class is certain. There is no join: each half ends in its own
 * return or throw.
 *
 * <p>Applied only when the block is not in a loop (a local slot that only the code behind the call touches is then
 * used once per call of the function, so the copy can have a slot of its own), the function has no try statement and
 * nothing overrides the target.
 */
public final class Speculation {

    private static final int MAX_REGION = 400;
    private static final int MAX_PER_FUNCTION = 2;

    /** The calls that are speculated on, and the class that is guessed. */
    private static final Map<String, String> TARGETS = Map.of(
            "java.util.List_iterator", "java.util.ArrayList",
            "java.util.Collection_iterator", "java.util.ArrayList",
            "java.util.Iterable_iterator", "java.util.ArrayList");

    public static final int[] DONE = new int[1];

    private final Hierarchy hierarchy;
    private final Map<String, IRFunction> callees;
    private int fresh;

    public Speculation(final Hierarchy hierarchy, final Map<String, IRFunction> callees) {
        this.hierarchy = hierarchy;
        this.callees = callees;
    }

    public void run(final IRFunction f) {
        if (f.isExternal() || f.blocks().isEmpty() || hasTry(f)) {
            return;
        }
        for (int n = 0; n < MAX_PER_FUNCTION; n++) {
            if (!speculateOnce(f)) {
                return;
            }
        }
    }

    private static boolean hasTry(final IRFunction f) {
        for (final IRBasicBlock b : f.blocks()) {
            if (b.label().startsWith("handler") || b.label().contains(".handler")) return true;
            for (final IRInstruction in : b.instructions()) {
                if (in instanceof IRInstruction.TryCatchRegion) return true;
            }
        }
        return false;
    }

    private boolean speculateOnce(final IRFunction f) {
        final Set<String> loops = Inliner.computeLoopBlocks(f);
        for (final IRBasicBlock block : new ArrayList<>(f.blocks())) {
            if (loops.contains(block.label())) continue;
            final List<IRInstruction> instrs = new ArrayList<>(block.instructions());
            for (int i = 0; i < instrs.size(); i++) {
                if (!(instrs.get(i) instanceof IRInstruction.Call call)) continue;
                final String cls = TARGETS.get(call.function());
                if (cls == null || call.args().size() != 1 || !(call.args().get(0) instanceof IRValue.Temp)) continue;
                final String target = cls + "_iterator";
                final IRFunction callee = callees.get(target);
                if (callee == null || callee.params.size() != 1 || hierarchy.mayBeOverridden(target)) continue;
                if (speculate(f, block, instrs, i, call, cls, target)) {
                    DONE[0]++;
                    return true;
                }
            }
        }
        return false;
    }

    private boolean speculate(final IRFunction f, final IRBasicBlock block, final List<IRInstruction> instrs,
                              final int callIndex, final IRInstruction.Call call, final String cls, final String target) {
        final int id = fresh++;
        final String fastLabel = block.label() + "$spec" + id;
        final String suffix = "$s" + id;
        final IRInstruction.Call direct = new IRInstruction.Call(CallKind.VIRTUAL, call.returnType(), call.paramTypes(),
                call.result(), target, call.args(), call.location());
        final List<IRInstruction> rest = new ArrayList<>(instrs.subList(callIndex, instrs.size()));
        rest.set(0, direct);
        final IRBasicBlock root = new IRBasicBlock(fastLabel, rest);

        // The region: the root and everything reachable from it.
        final Map<String, IRBasicBlock> byLabel = new HashMap<>();
        for (final IRBasicBlock b : f.blocks()) byLabel.put(b.label(), b);
        byLabel.put(root.label(), root);
        final Map<String, IRBasicBlock> region = new LinkedHashMap<>();
        final ArrayDeque<IRBasicBlock> todo = new ArrayDeque<>();
        todo.add(root);
        int size = 0;
        while (!todo.isEmpty()) {
            final IRBasicBlock b = todo.poll();
            if (region.containsKey(b.label())) continue;
            region.put(b.label(), b);
            if (b.label().equals(block.label())) return false; // a path back to the cut block: a loop
            size += b.instructions().size();
            if (size > MAX_REGION) return false;
            for (final IRInstruction in : b.instructions()) {
                for (final String l : targetsOf(in)) {
                    final IRBasicBlock next = byLabel.get(l);
                    if (next == null) return false;
                    todo.add(next);
                }
            }
        }

        // What the region defines gets new names in the copy; so do the slots that only the region touches.
        final Map<String, String> rename = new HashMap<>();
        for (final IRBasicBlock b : region.values()) {
            for (final IRInstruction in : b.instructions()) {
                final IRValue r = in.result();
                if (r == null) continue;
                if (!(r instanceof IRValue.Temp t)) return false;
                rename.put(t.name(), t.name() + suffix);
            }
        }
        // The instructions outside the region: all other blocks, and the first part of the cut block.
        final List<IRInstruction> outsideInstrs = new ArrayList<>();
        for (final IRBasicBlock b : f.blocks()) {
            if (region.containsKey(b.label())) continue;
            outsideInstrs.addAll(b == block ? instrs.subList(0, callIndex) : b.instructions());
        }
        final Set<String> usedOutside = new HashSet<>();
        for (final IRInstruction x : outsideInstrs) {
            if (x instanceof IRInstruction.Alloca) continue; // the definition of a slot is not a use
            ValueRewriter.rewrite(x, v -> {
                if (v instanceof IRValue.Temp t) usedOutside.add(t.name());
                return v;
            });
        }
        final Set<String> usedInRegion = new HashSet<>();
        for (final IRBasicBlock rb : region.values()) {
            for (final IRInstruction ri : rb.instructions()) {
                ValueRewriter.rewrite(ri, v -> {
                    if (v instanceof IRValue.Temp t) usedInRegion.add(t.name());
                    return v;
                });
            }
        }
        final List<IRInstruction> newAllocas = new ArrayList<>();
        for (final IRInstruction x : outsideInstrs) {
            if (x instanceof IRInstruction.Alloca a && a.result() instanceof IRValue.Temp t
                    && usedInRegion.contains(t.name()) && !usedOutside.contains(t.name())
                    && !t.name().contains("phi.")) {
                final String renamed = t.name() + suffix;
                rename.put(t.name(), renamed);
                newAllocas.add(new IRInstruction.Alloca(new IRValue.Temp(renamed, t.type()), a.allocType(), a.location()));
            }
        }

        final Map<String, String> relabel = new HashMap<>();
        for (final String l : region.keySet()) relabel.put(l, l + suffix);
        final List<IRBasicBlock> copies = new ArrayList<>();
        for (final IRBasicBlock b : region.values()) {
            final List<IRInstruction> out = new ArrayList<>();
            for (final IRInstruction in : b.instructions()) {
                // The copy keeps the interface call: the root of the original has the direct one.
                final IRInstruction src = in == direct ? call : in;
                final IRInstruction renamedReads = ValueRewriter.rewrite(src, v -> v instanceof IRValue.Temp t
                        && rename.containsKey(t.name()) ? new IRValue.Temp(rename.get(t.name()), t.type()) : v);
                final IRInstruction copy = relabel(withResult(renamedReads, rename), relabel);
                if (copy == null) return false;
                out.add(copy);
            }
            copies.add(new IRBasicBlock(relabel.get(b.label()), out));
        }

        // The cut: the block keeps its first part and chooses between the two halves.
        final IRValue source = call.args().get(0);
        final IRValue.Temp guard = new IRValue.Temp("spec" + id + ".is", IRType.BOOL);
        final IRType.Ptr type = new IRType.Ptr(IRType.BOOL, "L" + cls.replace('.', '/') + ";");
        for (final IRInstruction x : new ArrayList<>(block.instructions())) block.removeInstruction(x);
        for (final IRInstruction x : instrs.subList(0, callIndex)) block.add(x);
        block.add(new IRInstruction.InstanceOf(guard, source, type, call.location()));
        block.add(new IRInstruction.CondBranch(guard, root.label(), relabel.get(root.label()), call.location()));
        final IRBasicBlock entry = f.blocks().get(0);
        for (int h = 0; h < newAllocas.size(); h++) entry.add(h, newAllocas.get(h));
        f.addBlock(root);
        for (final IRBasicBlock c : copies) f.addBlock(c);
        return true;
    }

    private static List<String> targetsOf(final IRInstruction in) {
        return switch (in) {
            case IRInstruction.Branch b -> List.of(b.targetLabel());
            case IRInstruction.CondBranch c -> List.of(c.trueLabel(), c.falseLabel());
            case IRInstruction.TableSwitch s -> {
                final List<String> l = new ArrayList<>(s.caseLabels());
                l.add(s.defaultLabel());
                yield l;
            }
            case IRInstruction.LookupSwitch s -> {
                final List<String> l = new ArrayList<>(s.caseLabels());
                l.add(s.defaultLabel());
                yield l;
            }
            default -> List.of();
        };
    }

    private static IRInstruction relabel(final IRInstruction in, final Map<String, String> m) {
        if (in == null) return null;
        return switch (in) {
            case IRInstruction.Branch b -> new IRInstruction.Branch(m.getOrDefault(b.targetLabel(), b.targetLabel()), b.location());
            case IRInstruction.CondBranch c -> new IRInstruction.CondBranch(c.condition(),
                    m.getOrDefault(c.trueLabel(), c.trueLabel()), m.getOrDefault(c.falseLabel(), c.falseLabel()), c.location());
            case IRInstruction.TableSwitch s -> new IRInstruction.TableSwitch(s.selector(), s.low(), s.high(),
                    m.getOrDefault(s.defaultLabel(), s.defaultLabel()),
                    s.caseLabels().stream().map(l -> m.getOrDefault(l, l)).toList(), s.location());
            case IRInstruction.LookupSwitch s -> new IRInstruction.LookupSwitch(s.selector(),
                    m.getOrDefault(s.defaultLabel(), s.defaultLabel()), s.keys(),
                    s.caseLabels().stream().map(l -> m.getOrDefault(l, l)).toList(), s.location());
            default -> in;
        };
    }

    /** The instruction with its result renamed (null when the kind of instruction is not known: not copied). */
    private static IRInstruction withResult(final IRInstruction in, final Map<String, String> rename) {
        final IRValue r = in.result();
        if (!(r instanceof IRValue.Temp t) || !rename.containsKey(t.name())) {
            return in;
        }
        final IRValue n = new IRValue.Temp(rename.get(t.name()), t.type());
        return switch (in) {
            case IRInstruction.BinaryOp x -> new IRInstruction.BinaryOp(n, x.op(), x.left(), x.right(), x.location());
            case IRInstruction.Alloca x -> new IRInstruction.Alloca(n, x.allocType(), x.location());
            case IRInstruction.Load x -> new IRInstruction.Load(n, x.type(), x.ptr(), x.location());
            case IRInstruction.AllocaArray x -> new IRInstruction.AllocaArray(n, x.allocType(), x.size(), x.location());
            case IRInstruction.ArrayLoad x -> new IRInstruction.ArrayLoad(n, x.array(), x.index(), x.elemType(), x.location());
            case IRInstruction.ArrayLength x -> new IRInstruction.ArrayLength(n, x.array(), x.location());
            case IRInstruction.HeapAlloc x -> new IRInstruction.HeapAlloc(n, x.allocType(), x.location());
            case IRInstruction.StackAlloc x -> new IRInstruction.StackAlloc(n, x.allocType(), x.location());
            case IRInstruction.Call x -> new IRInstruction.Call(x.callKind(), x.returnType(), x.paramTypes(), n,
                    x.function(), x.args(), x.location());
            case IRInstruction.IndirectCall x -> new IRInstruction.IndirectCall(n, x.callee(), x.fnType(), x.args(), x.location());
            case IRInstruction.Cast x -> new IRInstruction.Cast(n, x.source(), x.targetType(), x.location());
            case IRInstruction.InstanceOf x -> new IRInstruction.InstanceOf(n, x.source(), x.type(), x.location());
            case IRInstruction.Move x -> new IRInstruction.Move(n, x.value(), x.location());
            case IRInstruction.Pop x -> new IRInstruction.Pop(n, x.location());
            case IRInstruction.Throw x -> new IRInstruction.Throw(n, x.type(), x.location());
            default -> null;
        };
    }
}
