package io.github.potjerodekool.nabu.backend.ir;

import io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction;
import io.github.potjerodekool.nabu.backend.ir.optimize.EscapeAnalysis;
import io.github.potjerodekool.nabu.backend.ir.optimize.StackAllocation;
import io.github.potjerodekool.nabu.backend.ir.optimize.ScalarReplacement;
import io.github.potjerodekool.nabu.backend.ir.optimize.Inliner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class Optimizer {

    /** -Dnabu.nullness.returnNull=false: a "return null" does not count in the return nullness of a function. */
    private static final boolean RETURN_NULL = !"false".equalsIgnoreCase(System.getProperty("nabu.nullness.returnNull"));

    /**
     * Cross-module optimalisatie: bouwt een globale callee-map over alle modules en
     * inlint triviale callees over module-grenzen heen, gevolgd door de per-functie passes.
     */
    public static List<IRModule> optimizeAll(final List<IRModule> modules) {
        final boolean timing = Boolean.getBoolean("nabu.closureStats");
        long mark = System.nanoTime();
        // Stap 0: TypeConsistency + PhiElimination op alle functies, zodat callees
        // Phi-vrij zijn en de inliner multi-blok callees kan handelen.
        final var allModules = on("parallel") ? modules.parallelStream() : modules.stream();
        allModules.forEach(m -> {
            for (final IRFunction f : m.functions()) {
                if (f.isExternal()) continue;
                io.github.potjerodekool.nabu.backend.ir.optimize.TypeConsistency.run(f);
                io.github.potjerodekool.nabu.backend.ir.PhiElimination.run(f);
            }
        });

        if (timing) { mark = phase("type consistency + phi elimination", mark); }
        // Globale callee-map.
        final io.github.potjerodekool.nabu.backend.ir.optimize.CalleeMap globalCallees = new io.github.potjerodekool.nabu.backend.ir.optimize.CalleeMap();
        for (final IRModule m : modules) {
            for (final IRFunction f : m.functions()) {
                if (!f.isExternal()) globalCallees.add(f);
            }
        }
        // Overloads share a function name in the IR (the emitter tells them apart by their parameter types), so a call
        // cannot be tied to a body by its name alone: such a callee is unknown to the passes that follow.
        // A function that the C runtime defines (a BIND of jcl_lite.c / nabu_runtime.c) is run from C, not from its IR
        // body: the body says nothing about what the real function does with its arguments (it may keep them), so
        // such a callee is unknown too. -Dnabu.opt.bindAware=false switches this off.
        if (!"false".equals(System.getProperty("nabu.opt.bindAware"))) {
            final int before = globalCallees.size();
            for (final String bound : io.github.potjerodekool.nabu.backend.ir.optimize.RuntimeSymbols.load()) globalCallees.forget(bound);
            if (timing) { System.err.println("[nabu/IR] bound to the C runtime, unknown to the passes: " + (before - globalCallees.size())); }
        }
        // Call-site telling over alle modules.
        final Map<String, Integer> globalCallCounts = new HashMap<>();
        for (final IRModule m : modules) {
            for (final IRFunction f : m.functions()) {
                if (f.isExternal()) continue;
                for (final IRBasicBlock b : f.blocks()) {
                    for (final IRInstruction in : b.instructions()) {
                        if (in instanceof IRInstruction.Call c) {
                            globalCallCounts.merge(c.function(), 1, Integer::sum);
                        }
                    }
                }
            }
        }

        if (timing) { mark = phase("callee map + call counts", mark); }
        // Escape-analyse (analyse-only): rapporteer niet-ontsnappende allocaties.
        if (Boolean.getBoolean("nabu.escapeStats")) {
            int total = 0, nonEsc = 0;
            EscapeAnalysis.DUMPING = true;
            for (final IRModule m : modules) {
                for (final IRFunction f : m.functions()) {
                    if (f.isExternal()) continue;
                    final EscapeAnalysis.Result r = EscapeAnalysis.analyze(f, globalCallees);
                    total += r.totalAllocs;
                    nonEsc += r.nonEscaping.size();
                }
            }
            EscapeAnalysis.DUMPING = false;
            System.err.println("[nabu/IR] escape analysis: " + nonEsc + " of " + total
                    + " HeapAllocs do not escape their method");
            EscapeAnalysis.REASONS.entrySet().stream()
                    .sorted(java.util.Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(40)
                    .forEach(e -> System.err.println("[nabu/IR]   " + e.getValue() + " x " + e.getKey()));
        }

        if (Boolean.getBoolean("nabu.speculate")) {
            final var specHierarchy = new io.github.potjerodekool.nabu.backend.ir.optimize.Hierarchy(modules);
            final var speculation = new io.github.potjerodekool.nabu.backend.ir.optimize.Speculation(specHierarchy, globalCallees);
            for (final IRModule m : modules) {
                for (final IRFunction f : m.functions()) {
                    speculation.run(f);
                }
            }
            if (System.getProperty("nabu.speculate.report") != null) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("nabu.speculate.report")),
                            "speculated: " + io.github.potjerodekool.nabu.backend.ir.optimize.Speculation.DONE[0] + "\n");
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        }
        final Inliner globalInliner = new Inliner(globalCallees, globalCallCounts)
                .hierarchy(new io.github.potjerodekool.nabu.backend.ir.optimize.Hierarchy(modules));

        // Inline in elke functie van elke module (mutates in place).
        for (final IRModule m : modules) {
            for (final IRFunction f : m.functions()) {
                if (f.isExternal()) continue;
                if (on("inline")) globalInliner.run(f);
            }
        }

        // -Dnabu.callStats.file=<file> -Dnabu.callStats=<suffix>: the calls that remain after inlining, by callee and kind.
        if (System.getProperty("nabu.callStats.file") != null) {
            final String suffix = System.getProperty("nabu.callStats", "_iterator");
            final Map<String, Integer> counts = new java.util.TreeMap<>();
            final io.github.potjerodekool.nabu.backend.ir.optimize.Hierarchy hierarchy =
                    new io.github.potjerodekool.nabu.backend.ir.optimize.Hierarchy(modules);
            for (final IRModule m : modules) {
                for (final IRFunction f : m.functions()) {
                    if (f.isExternal()) continue;
                    for (final IRBasicBlock b : f.blocks()) {
                        for (final IRInstruction in : b.instructions()) {
                            if (in instanceof IRInstruction.Call c && c.function().endsWith(suffix)) {
                                counts.merge(c.function() + "\t" + c.callKind() + "\t"
                                        + (globalCallees.get(c.function()) != null ? "body" : "no body") + "\t"
                                        + Math.min(hierarchy.instantiatedTargets(c.function()).size(), 9), 1, Integer::sum);
                            }
                        }
                    }
                }
            }
            final StringBuilder out = new StringBuilder();
            counts.forEach((k, v) -> out.append(v).append('\t').append(k).append('\n'));
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("nabu.callStats.file")), out.toString());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        // -Dnabu.typeFlow.file=<file> [-Dnabu.callStats=<suffix>]: the classes that the receiver of each remaining call of that
        // function can have, according to a whole-program type-flow analysis.
        if (System.getProperty("nabu.typeFlow.file") != null) {
            final String suffix = System.getProperty("nabu.callStats", "_iterator");
            final io.github.potjerodekool.nabu.backend.ir.optimize.Hierarchy hierarchy =
                    new io.github.potjerodekool.nabu.backend.ir.optimize.Hierarchy(modules);
            final long t0 = System.nanoTime();
            final io.github.potjerodekool.nabu.backend.ir.optimize.TypeFlow flow =
                    new io.github.potjerodekool.nabu.backend.ir.optimize.TypeFlow(modules, globalCallees, hierarchy);
            final Map<String, Integer> counts = new java.util.TreeMap<>();
            for (final IRModule m : modules) {
                for (final IRFunction f : m.functions()) {
                    if (f.isExternal()) continue;
                    for (final IRBasicBlock b : f.blocks()) {
                        for (final IRInstruction in : b.instructions()) {
                            if (in instanceof IRInstruction.Call c && c.function().endsWith(suffix)) {
                                final var cls = flow.argClasses(f, c, 0);
                                counts.merge(c.function() + "\t" + (cls.size() > 3 ? cls.size() + " classes" : String.join(",", cls)), 1, Integer::sum);
                            }
                        }
                    }
                }
            }
            final StringBuilder out = new StringBuilder("# analysis took " + (System.nanoTime() - t0) / 1_000_000 + " ms\n");
            counts.forEach((k, v) -> out.append(v).append('\t').append(k).append('\n'));
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("nabu.typeFlow.file")), out.toString());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        if (timing) { mark = phase("inliner", mark); }
        // Stack-allocation van niet-ontsnappende allocs (opt-in).
        final List<IRModule> stackModules = new ArrayList<>();
        for (final IRModule m : modules) {
            stackModules.add(StackAllocation.run(m, globalCallees));
        }

        if (Boolean.getBoolean("nabu.escapeStats")) {
            int stack = 0, heap = 0;
            for (final IRModule m : stackModules) {
                for (final IRFunction f : m.functions()) {
                    if (f.isExternal()) continue;
                    for (final var b : f.blocks()) {
                        for (final var in : b.instructions()) {
                            if (in instanceof io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction.StackAlloc) stack++;
                            else if (in instanceof io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction.HeapAlloc) heap++;
                        }
                    }
                }
            }
            System.err.println("[nabu/IR] after inlining and stack allocation: " + stack + " StackAllocs, " + heap + " HeapAllocs");
        }

        // Scalar replacement van niet-ontsnappende allocs (opt-in, single-block).
        final List<IRModule> scalarModules = new ArrayList<>();
        for (final IRModule m : stackModules) {
            scalarModules.add(ScalarReplacement.run(m, globalCallees));
        }
        if (timing) { mark = phase("stack allocation + scalar replacement", mark); }
        // use scalarModules for per-function passes
        modules.clear();
        modules.addAll(scalarModules);

        // Interprocedurale nullness: bereken return-nullness per functie.
        for (final IRModule m : modules) {
            for (final IRFunction f : m.functions()) {
                if (f.isExternal()) continue;
                try {
                    final var res = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessFlow.analyzeChecked(f);
                    // Vind return-instructies
                    io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness rn =
                        io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.UNKNOWN;
                    boolean any = false;
                    for (final var b : f.blocks()) {
                        for (final var instr : b.instructions()) {
                            if (instr instanceof io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction.Return r
                                    && r.value() != null) {
                                final String vname = (r.value() instanceof io.github.potjerodekool.nabu.backend.ir.values.IRValue.Temp t)
                                        ? t.name()
                                        : (r.value() instanceof io.github.potjerodekool.nabu.backend.ir.values.IRValue.Named n) ? n.name() : null;
                                if (vname != null) {
                                    {
                                    final var nv = res.inAt(b.label(), vname);
                                        if (nv != null) {
                                            if (!any) { rn = nv; any = true; }
                                            else if (rn != nv) rn = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.UNKNOWN;
                                        }
                                    }
                                }
                                else if (RETURN_NULL && r.value() instanceof io.github.potjerodekool.nabu.backend.ir.values.IRValue.ConstNull) {
                                    // a "return null" counts: without it a function with "return t" under "t != null" and "return null" was NON_NULL
                                    if (!any) { rn = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.NULL; any = true; }
                                    else if (rn != io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.NULL) rn = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.UNKNOWN;
                                }
                            }
                        }
                    }
                    io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessAnalysis.setReturnNullness(f.name, rn);
                } catch (Exception ignored) {}
            }
        }

        if (timing) { mark = phase("interprocedural nullness", mark); }
        // Invalideer dataflow-cache voor alle functies (IR is gemuteerd).
        for (final IRModule m : modules) {
            for (final IRFunction f : m.functions()) {
                io.github.potjerodekool.nabu.backend.ir.dataflow.DataFlowCache.invalidate(f);
            }
        }

        // Per-functie passes. Each changes only its own function, so they run side by side; the order of the modules
        // and of their functions stays. -Dnabu.opt.parallel=false runs them one after the other.
        final var functionModules = on("parallel") ? stackModules.parallelStream() : stackModules.stream();
        final List<IRModule> result = new ArrayList<>(functionModules
                .map(m -> m.withFunctions(m.functions().stream()
                        .map(f -> f.isExternal() ? f : Optimizer.optimize(f))
                        .toList()))
                .toList());
        if (timing) { phase("per-function passes", mark); }
        return result;
    }

    /** -Dnabu.closureStats=true: the time of each phase of the cross-module optimizer. */
    private static long phase(final String name, final long since) {
        final long now = System.nanoTime();
        System.err.println("[Optimizer] " + name + ": " + (now - since) / 1_000_000L + " ms");
        return now;
    }

    public static IRModule optimize(final IRModule module) {
        // Bouw een callee-map voor inlining (alleen functies in deze module).
        final Map<String, IRFunction> calleeMap = new HashMap<>();
        for (final IRFunction f : module.functions()) {
            if (!f.isExternal()) calleeMap.put(f.name, f);
        }

        // Tel call-sites per callee (voor single-use heuristiek).
        final Map<String, Integer> callCounts = new HashMap<>();
        for (final IRFunction f : module.functions()) {
            if (f.isExternal()) continue;
            for (final IRBasicBlock b : f.blocks()) {
                for (final IRInstruction in : b.instructions()) {
                    if (in instanceof IRInstruction.Call c) {
                        callCounts.merge(c.function(), 1, Integer::sum);
                    }
                }
            }
        }

        // Eerst inlinen (kan functies vergroten, daarna per-functie passes).
        final Inliner inliner = new Inliner(calleeMap, callCounts);
        final var inlinedFunctions = module.functions().stream()
                .map(f -> {
                    if (f.isExternal()) return f;
                    inliner.run(f);
                    return f;
                })
                .toList();
        final var moduleAfterInline = module.withFunctions(inlinedFunctions);

        final var optimizedFunctions = moduleAfterInline.functions().stream()
                .map(Optimizer::optimize)
                .toList();
        // Interprocedurale nullness (single-module).
        for (final IRFunction f : optimizedFunctions) {
            if (f.isExternal()) continue;
            try {
                final var res = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessFlow.analyzeChecked(f);
                io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness rn =
                        io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.UNKNOWN;
                boolean any = false;
                for (final var b : f.blocks()) {
                    for (final var instr : b.instructions()) {
                        if (instr instanceof io.github.potjerodekool.nabu.backend.ir.instructions.IRInstruction.Return r
                                && r.value() != null) {
                            final String vname = (r.value() instanceof io.github.potjerodekool.nabu.backend.ir.values.IRValue.Temp t)
                                    ? t.name()
                                    : (r.value() instanceof io.github.potjerodekool.nabu.backend.ir.values.IRValue.Named n) ? n.name() : null;
                            if (vname != null) {
                                {
                                final var nv = res.inAt(b.label(), vname);
                                    if (nv != null) {
                                        if (!any) { rn = nv; any = true; }
                                        else if (rn != nv) rn = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.UNKNOWN;
                                    }
                                }
                            }
                            else if (RETURN_NULL && r.value() instanceof io.github.potjerodekool.nabu.backend.ir.values.IRValue.ConstNull) {
                                // a "return null" counts: without it a function with "return t" under "t != null" and "return null" was NON_NULL
                                if (!any) { rn = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.NULL; any = true; }
                                else if (rn != io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.NULL) rn = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.Nullness.UNKNOWN;
                            }
                        }
                    }
                }
                io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.NullnessAnalysis.setReturnNullness(f.name, rn);
            } catch (Exception ignored) {}
        }
        return moduleAfterInline.withFunctions(optimizedFunctions);
    }

    public static IRFunction optimize(IRFunction irFunction) {
        // Invalideer dataflow-cache: de IR verandert door optimalisatie.
        io.github.potjerodekool.nabu.backend.ir.dataflow.DataFlowCache.invalidate(irFunction);
        // Stap 0: TypeConsistency moet altijd draaien, ook voor functies met Phis,
        // omdat type-conflicten in Phis leiden tot ongeldige stack-map frames.
        irFunction = io.github.potjerodekool.nabu.backend.ir.optimize.TypeConsistency.run(irFunction);

        // Stap 0b: Elimineer phi's toegevoegd door TypeConsistency
        io.github.potjerodekool.nabu.backend.ir.PhiElimination.run(irFunction);

        // Conservatieve guard: functies met Phi-instructies (SSA-joins door
        // if/loops/ternary/try-catch) worden NIET verder geoptimaliseerd. De eerste
        // versies van ConstantFolder/CopyPropagation/GVN/DCE zijn onzuiter in
        // combinatie met Phi's (dode register-referenties: 'Onbekend register',
        // 'Expected I, but found .'). Pass-by-pass vekken in de pipeline loop
        // is het onderzoekaandachtsveld (BISECT).
        // Stap 1: Verwijder onnodige branches (bestaande logica)
        if (on("branches")) irFunction = removeRedundantBranches(irFunction);

        // Stap 1b: Elimineer onbereikbare blokken op basis van SCCP.
        if (on("unreachable")) irFunction = removeUnreachableBlocks(irFunction);

        // Stap 2: alle passes draaien nu op alle functies. GVN is per-blok en
        // slaat Phis over (eigen value number), dus Phi-veilig in deze vorm.
        if (on("fold")) new io.github.potjerodekool.nabu.backend.ir.optimize.ConstantFolder().run(irFunction);
        if (on("copyprop")) new io.github.potjerodekool.nabu.backend.ir.optimize.CopyPropagation().run(irFunction);
        if (on("gvn")) new io.github.potjerodekool.nabu.backend.ir.optimize.GlobalValueNumbering().run(irFunction);
        if (on("dce")) new io.github.potjerodekool.nabu.backend.ir.optimize.DeadCodeElimination().run(irFunction);
        // Tweede ronde: constant folding kan na GVN nieuwe constanten opleveren.
        if (on("fold")) new io.github.potjerodekool.nabu.backend.ir.optimize.ConstantFolder().run(irFunction);
        if (on("dce")) new io.github.potjerodekool.nabu.backend.ir.optimize.DeadCodeElimination().run(irFunction);

        return irFunction;
    }

    /**
     * Switch per optimizer pass for bisecting a miscompilation: {@code -Dnabu.opt.<pass>=false} skips it
     * (inline, branches, unreachable, fold, copyprop, gvn, dce), and {@code parallel} runs the passes one function after
     * the other.
     */
    private static boolean on(final String pass) {
        return !"false".equalsIgnoreCase(System.getProperty("nabu.opt." + pass));
    }

    /**
     * Verwijder branches die naar het direct volgende blok wijzen (redundante
     * goto) door dat blok in de voorgaande te <i>vouwen</i>.
     *
     * <p>Alleen de branch schrappen is onvoldoende: het blok houdt dan geen
     * terminator en de LLVM-verifier weigert de module ("Basic Block in
     * function ... does not have terminator"). De opvolgende instructies
     * moeten dus in hetzelfde blok terechtkomen.
     *
     * <p>Het vouwen is alleen veilig als het doelblok precies één predecessor
     * heeft (anders verliezen andere takken hun sprongdoel). Het doelblok
     * verdwijnt daardoor als label; de nieuwe label van de {@code br} in het
     * bronblok wordt daarom met dezelfde regel meegevouwen.
     */
    private static IRFunction removeRedundantBranches(IRFunction irFunction) {
        final var original = irFunction.blocks();
        final var predecessors = countPredecessors(original);

        final var newBlocks = new ArrayList<IRBasicBlock>();
        int i = 0;
        while (i < original.size()) {
            final var block = original.get(i);
            final var merged = new IRBasicBlock(block.label());

            for (final var instr : block.instructions()) {
                merged.add(instr);
            }

            // Volg zolang de laatste instructie een branch is naar het blok
            // daadirect erop, en dat blok geen andere predecessors heeft.
            while (i + 1 < original.size()) {
                final var next = original.get(i + 1);
                if (!branchesTo(merged.getTerminator(), next.label())
                        || predecessors.getOrDefault(next.label(), 0) != 1) {
                    break;
                }

                // De overbodige branch zelf niet overnemen; de instructies erachter wel.
                final var nextInstructions = new ArrayList<>(next.instructions());
                nextInstructions.remove(merged.getTerminator());
                for (final var instr : nextInstructions) {
                    merged.add(instr);
                }
                i++;
            }

            newBlocks.add(merged);
            i++;
        }

        return irFunction.withBlocks(newBlocks);
    }

    /** Elimineert onbereikbare basic blocks op basis van SCCP. */
    private static IRFunction removeUnreachableBlocks(IRFunction irFunction) {
        if (irFunction.isExternal() || irFunction.blocks().isEmpty()) return irFunction;
        // The handler blocks of a try/catch have no CFG predecessor (the exception reaches them), so SCCP, which
        // starts at the entry block, marks them unreachable and they would be deleted: no catch would ever match.
        for (final var block : irFunction.blocks()) {
            for (final var instr : block.instructions()) {
                if (instr instanceof IRInstruction.TryCatchRegion) return irFunction;
            }
        }
        final var sccp = io.github.potjerodekool.nabu.backend.ir.dataflow.analysis.SparseConditionalConstantPropagation.analyze(irFunction);
        final var original = irFunction.blocks();
        final var newBlocks = new ArrayList<IRBasicBlock>();
        boolean changed = false;
        for (final var block : original) {
            if (sccp.isExecutable(block.label())) {
                newBlocks.add(block);
            } else {
                changed = true;
            }
        }
        if (!changed) return irFunction;
        return irFunction.withBlocks(newBlocks);
    }

    /** Aantal keer dat elk blok-label als sprongdoel wordt genoemd. */
    private static Map<String, Integer> countPredecessors(final List<IRBasicBlock> blocks) {
        final Map<String, Integer> counts = new HashMap<>();
        for (final var block : blocks) {
            for (final var successor : block.getSuccessors().values()) {
                if (successor != null) {
                    counts.merge(successor, 1, Integer::sum);
                }
            }
        }
        return counts;
    }

    private static boolean branchesTo(final IRInstruction terminator, final String label) {
        return terminator instanceof IRInstruction.Branch branch
                && branch.targetLabel().equals(label);
    }
}
