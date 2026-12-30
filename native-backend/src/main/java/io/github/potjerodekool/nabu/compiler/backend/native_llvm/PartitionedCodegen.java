package io.github.potjerodekool.nabu.compiler.backend.native_llvm;

import io.github.potjerodekool.nabu.backend.CompileOptions;
import io.github.potjerodekool.nabu.util.CompileException;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.SizeTPointer;
import org.bytedeco.llvm.LLVM.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.bytedeco.llvm.global.LLVM.*;

/**
 * Optimizes and compiles one large LLVM module as several partitions in
 * parallel, each in its own LLVM context and on its own thread (LLVM's
 * optimizer and code generator are single-threaded per module).
 *
 * <p>The module is split by function: every defined function is owned by
 * exactly one partition, assigned in module order (so the functions of one
 * class stay together) with roughly equal instruction counts. A global
 * variable is owned by the partition of its first user. In each partition the
 * functions and globals of other partitions become declarations, so the
 * partitions' object files link into the same program as the whole module.</p>
 *
 * <ul>
 *   <li>A private or internal symbol that is used from another partition is
 *   made external (hidden, with a {@code .xp} suffix so it cannot clash with
 *   a runtime symbol).</li>
 *   <li>{@code unnamed_addr} constants without references (string data) are
 *   copied into every partition that uses them instead.</li>
 *   <li>Small functions are also copied into every other partition as
 *   {@code available_externally}, so cross-partition calls to them can still
 *   be inlined (as ThinLTO's function import does). The optimizer drops those
 *   copies before code generation.</li>
 *   <li>{@code @llvm.global_ctors} stays in partition 0 only.</li>
 * </ul>
 *
 * <p>The split happens on bitcode: the prepared module is written once to a
 * memory buffer and every partition parses its own copy.</p>
 */
final class PartitionedCodegen {

    /** Functions with at most this many instructions are copied for inlining. */
    private static final int IMPORT_LIMIT = Integer.getInteger("nabu.llvm.importLimit", 40);

    private static final String XP_SUFFIX = ".xp";

    private static final boolean TIMING = Boolean.getBoolean("nabu.llvm.partitionTiming");

    private final int partitions;
    /** The function bodies of the program, counted before the module is released (the size of the work). */
    private int definedFunctions;
    private final Map<Long, Integer> functionOwner = new HashMap<>();
    private final Map<Long, Integer> globalOwner = new HashMap<>();
    private final Map<String, Integer> functionOwnerByName = new HashMap<>();
    private final Map<String, Integer> globalOwnerByName = new HashMap<>();
    private final Set<String> duplicable = new HashSet<>();
    /** Small functions copied into other partitions: name → those partitions. */
    private final Map<String, BitSet> imported = new HashMap<>();

    private PartitionedCodegen(final int partitions) {
        this.partitions = partitions;
    }

    /**
     * The number of partitions for a module with {@code definedFunctions}
     * function bodies: 1 for small modules (unit tests), otherwise the
     * system property {@code nabu.llvm.partitions} or a quarter of the number of
     * logical processors, at least 2 and at most 8. (Measured on the petstore
     * at -O2, 8 cores with hyper-threading: 4 partitions on 4 threads build in
     * 8 min 14 s, 8 partitions on 4 threads in 10 min 15 s: every partition
     * gets a copy of the small functions it calls, so more partitions is more
     * work in total; a program in 2 partitions on one thread took 14 min 56 s.)
     * <p>
     * The number is part of what comes out: other partitions give other bytes. With {@code SOURCE_DATE_EPOCH} set (the build
     * is meant to be reproducible) it therefore does not follow the machine: 4, unless the property says otherwise.
     */
    static int partitionCount(final int definedFunctions) {
        return partitionCount(definedFunctions, Runtime.getRuntime().availableProcessors(), System.getenv("SOURCE_DATE_EPOCH") != null);
    }

    static int partitionCount(final int definedFunctions, final int processors, final boolean reproducible) {
        final String configured = System.getProperty("nabu.llvm.partitions");
        if (configured != null) {
            try {
                return Math.max(1, Integer.parseInt(configured.trim()));
            } catch (final NumberFormatException e) {
                // fall through to the default
            }
        }
        if (definedFunctions < 2000) {
            return 1;
        }
        return reproducible ? 4 : Math.max(2, Math.min(8, processors / 4));
    }

    static int countDefinedFunctions(final LLVMModuleRef mod) {
        int count = 0;
        for (LLVMValueRef f = LLVMGetFirstFunction(mod); f != null && !f.isNull(); f = LLVMGetNextFunction(f)) {
            if (LLVMIsDeclaration(f) == 0) {
                count++;
            }
        }
        return count;
    }

    /**
     * Splits {@code mod} into {@code partitions} parts, optimizes them with
     * {@code pipeline} and writes one object file per part. {@code mod} is
     * changed (symbols made external) but stays valid.
     *
     * @return the object files, partition 0 first
     */
    static List<Path> compile(final LLVMModuleRef mod,
                              final int partitions,
                              final String triple,
                              final String pipeline,
                              final List<Path> objectFiles,
                              final Runnable releaseModule) throws CompileException {
        final var codegen = new PartitionedCodegen(partitions);
        codegen.definedFunctions = countDefinedFunctions(mod);
        final long t0 = System.nanoTime();
        codegen.assignOwners(mod);
        // The bitcode goes to a file that every partition maps: the pages are file backed (the operating system
        // can drop them) instead of a private copy of hundreds of megabytes in this process.
        final Path bitcodeFile = objectFiles.get(0).resolveSibling(
                objectFiles.get(0).getFileName() + ".bc");
        if (LLVMWriteBitcodeToFile(mod, new BytePointer(bitcodeFile.toString())) != 0) {
            throw new CompileException("Could not write the bitcode to " + bitcodeFile);
        }
        final long t1 = System.nanoTime();
        System.err.println("[NativeLLVMBackend] split into " + partitions + " partitions ("
                + codegen.imported.size() + " small functions copied): "
                + (t1 - t0) / 1_000_000L + " ms");
        // The partitions read the bitcode, not the module: with the module still alive a large program (200000
        // functions) holds one more copy of itself during the whole code generation.
        releaseModule.run();
        releaseJavaHeap();
        try {
            codegen.compilePartitions(bitcodeFile, triple, pipeline, objectFiles);
        } finally {
            try {
                java.nio.file.Files.deleteIfExists(bitcodeFile);
            } catch (final java.io.IOException e) {
                // a temporary file; the next build overwrites it
            }
        }
        return objectFiles;
    }

    /**
     * The Java side of the program (class files, IR) is garbage by now, but the JVM keeps the heap it grew to
     * (gigabytes for a large program) as long as nothing shrinks it, next to the memory of the code generation.
     */
    private static void releaseJavaHeap() {
        final Runtime rt = Runtime.getRuntime();
        final long before = rt.totalMemory();
        System.gc();
        if (Boolean.getBoolean("nabu.heapHistogram")) {
            try {
                final Object histogram = java.lang.management.ManagementFactory.getPlatformMBeanServer().invoke(
                        new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"),
                        "gcClassHistogram", new Object[] {null}, new String[] {"[Ljava.lang.String;"});
                final String[] lines = String.valueOf(histogram).split("\\R");
                System.err.println("[NativeLLVMBackend] java heap histogram:");
                for (int i = 0; i < Math.min(lines.length, 40); i++) {
                    System.err.println("  " + lines[i]);
                }
            } catch (final Exception e) {
                System.err.println("[NativeLLVMBackend] no heap histogram: " + e);
            }
            if ("exit".equals(System.getProperty("nabu.heapHistogramThen"))) {
                System.err.flush();
                Runtime.getRuntime().halt(3); // a diagnostic run: the code generation itself is not wanted
            }
        }
        if (TIMING) {
            System.err.println("[NativeLLVMBackend] java heap before code generation: committed "
                    + before / (1 << 20) + " MB -> " + rt.totalMemory() / (1 << 20) + " MB, used "
                    + (rt.totalMemory() - rt.freeMemory()) / (1 << 20) + " MB");
        }
    }

    // -------------------------------------------------------
    // Ownership (on the whole module)
    // -------------------------------------------------------

    private void assignOwners(final LLVMModuleRef mod) {
        // Functions: contiguous chunks of roughly equal size, in module order.
        final List<LLVMValueRef> defined = new ArrayList<>();
        final List<Integer> sizes = new ArrayList<>();
        long total = 0;
        for (LLVMValueRef f = LLVMGetFirstFunction(mod); f != null && !f.isNull(); f = LLVMGetNextFunction(f)) {
            if (LLVMIsDeclaration(f) == 0) {
                final int size = instructionCount(f);
                defined.add(f);
                sizes.add(size);
                total += size;
            }
        }
        final double perPartition = (double) total / partitions;
        long running = 0;
        for (int i = 0; i < defined.size(); i++) {
            final int partition = (int) Math.min(partitions - 1, (long) (running / perPartition));
            functionOwner.put(defined.get(i).address(), partition);
            running += sizes.get(i);
        }

        // Globals: the partition of their first user; partition 0 if unused.
        final List<LLVMValueRef> globals = new ArrayList<>();
        for (LLVMValueRef g = LLVMGetFirstGlobal(mod); g != null && !g.isNull(); g = LLVMGetNextGlobal(g)) {
            if (LLVMIsDeclaration(g) == 0) {
                globals.add(g);
                if (isLocal(g) && LLVMIsGlobalConstant(g) != 0
                        && LLVMGetUnnamedAddress(g) == LLVMGlobalUnnamedAddr
                        && LLVMIsAConstantDataSequential(LLVMGetInitializer(g)) != null) {
                    duplicable.add(name(g));
                }
            }
        }
        for (final LLVMValueRef g : globals) {
            ownerOfGlobal(g);
        }

        // Local symbols used from another partition become external.
        for (final LLVMValueRef f : defined) {
            if (isLocal(f) && usedOutside(f, functionOwner.get(f.address()))) {
                externalize(f);
            }
        }
        for (final LLVMValueRef g : globals) {
            if (isLocal(g) && !duplicable.contains(name(g))
                    && usedOutside(g, globalOwner.get(g.address()))) {
                externalize(g);
            }
        }

        for (final LLVMValueRef f : defined) {
            functionOwnerByName.put(name(f), functionOwner.get(f.address()));
        }
        chooseImports(defined, sizes);
        for (final LLVMValueRef g : globals) {
            globalOwnerByName.put(name(g), globalOwner.get(g.address()));
        }
    }

    /**
     * Copies a small function into the partitions that use it, also through
     * another copied function (after inlining that one, its calls are there).
     */
    private void chooseImports(final List<LLVMValueRef> defined, final List<Integer> sizes) {
        final Map<Long, BitSet> users = new HashMap<>();
        for (int i = 0; i < defined.size(); i++) {
            final LLVMValueRef f = defined.get(i);
            if (sizes.get(i) <= IMPORT_LIMIT && isImportable(f)) {
                users.put(f.address(), new BitSet(partitions));
            }
        }
        final Map<Long, List<Long>> importedCallers = new HashMap<>();
        for (final LLVMValueRef f : defined) {
            final BitSet parts = users.get(f.address());
            if (parts == null) {
                continue;
            }
            for (LLVMUseRef u = LLVMGetFirstUse(f); u != null && !u.isNull(); u = LLVMGetNextUse(u)) {
                final LLVMValueRef user = LLVMGetUser(u);
                if (LLVMIsAInstruction(user) == null) {
                    continue; // a vtable entry is no inlining opportunity
                }
                final LLVMValueRef caller = LLVMGetBasicBlockParent(LLVMGetInstructionParent(user));
                parts.set(functionOwner.getOrDefault(caller.address(), 0));
                if (users.containsKey(caller.address()) && caller.address() != f.address()) {
                    importedCallers.computeIfAbsent(f.address(), k -> new ArrayList<>()).add(caller.address());
                }
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (final var entry : importedCallers.entrySet()) {
                final BitSet parts = users.get(entry.getKey());
                final int before = parts.cardinality();
                for (final Long caller : entry.getValue()) {
                    parts.or(users.get(caller));
                }
                changed |= parts.cardinality() != before;
            }
        }
        for (final LLVMValueRef f : defined) {
            final BitSet parts = users.get(f.address());
            if (parts != null) {
                parts.clear(functionOwner.get(f.address()));
                if (!parts.isEmpty()) {
                    imported.put(name(f), parts);
                }
            }
        }
    }

    private static int instructionCount(final LLVMValueRef f) {
        int count = 0;
        for (LLVMBasicBlockRef bb = LLVMGetFirstBasicBlock(f); bb != null && !bb.isNull(); bb = LLVMGetNextBasicBlock(bb)) {
            for (LLVMValueRef i = LLVMGetFirstInstruction(bb); i != null && !i.isNull(); i = LLVMGetNextInstruction(i)) {
                count++;
            }
        }
        return count;
    }

    private int ownerOfGlobal(final LLVMValueRef g) {
        final Integer known = globalOwner.get(g.address());
        if (known != null) {
            return known;
        }
        globalOwner.put(g.address(), 0); // guards against cycles through initializers
        final int owner = firstUserPartition(g);
        globalOwner.put(g.address(), owner < 0 ? 0 : owner);
        return owner < 0 ? 0 : owner;
    }

    /** The partition of the first user of {@code value}, or -1 without users. */
    private int firstUserPartition(final LLVMValueRef value) {
        for (LLVMUseRef u = LLVMGetFirstUse(value); u != null && !u.isNull(); u = LLVMGetNextUse(u)) {
            final int partition = partitionOfUser(LLVMGetUser(u));
            if (partition >= 0) {
                return partition;
            }
        }
        return -1;
    }

    private int partitionOfUser(final LLVMValueRef user) {
        if (LLVMIsAInstruction(user) != null) {
            final LLVMValueRef fn = LLVMGetBasicBlockParent(LLVMGetInstructionParent(user));
            return functionOwner.getOrDefault(fn.address(), 0);
        }
        if (LLVMIsAFunction(user) != null) {
            return functionOwner.getOrDefault(user.address(), 0);
        }
        if (LLVMIsAGlobalVariable(user) != null) {
            return ownerOfGlobal(user);
        }
        if (LLVMIsAConstant(user) != null) {
            return firstUserPartition(user);
        }
        return -1;
    }

    private boolean usedOutside(final LLVMValueRef value, final int owner) {
        for (LLVMUseRef u = LLVMGetFirstUse(value); u != null && !u.isNull(); u = LLVMGetNextUse(u)) {
            final LLVMValueRef user = LLVMGetUser(u);
            if (LLVMIsAInstruction(user) != null || LLVMIsAFunction(user) != null
                    || LLVMIsAGlobalVariable(user) != null) {
                if (partitionOfUser(user) != owner) {
                    return true;
                }
            } else if (LLVMIsAConstant(user) != null && usedOutside(user, owner)) {
                return true;
            }
        }
        return false;
    }

    private static void externalize(final LLVMValueRef value) {
        LLVMSetValueName2(value, name(value) + XP_SUFFIX, name(value).length() + XP_SUFFIX.length());
        LLVMSetLinkage(value, LLVMExternalLinkage);
        LLVMSetVisibility(value, LLVMHiddenVisibility);
    }

    /**
     * A function can be copied into other partitions if it only refers to
     * symbols every partition can see: external symbols and duplicable
     * constants.
     */
    private boolean isImportable(final LLVMValueRef f) {
        if (isLocal(f)) {
            return false;
        }
        // A weak function (the stub of a JDK function without an implementation) is replaced by a definition in the
        // C runtime when the program is linked; a copy inlined into another partition would keep the stub.
        if (LLVMGetLinkage(f) == LLVMWeakAnyLinkage) {
            return false;
        }
        for (LLVMBasicBlockRef bb = LLVMGetFirstBasicBlock(f); bb != null && !bb.isNull(); bb = LLVMGetNextBasicBlock(bb)) {
            for (LLVMValueRef i = LLVMGetFirstInstruction(bb); i != null && !i.isNull(); i = LLVMGetNextInstruction(i)) {
                if (!onlyVisibleReferences(i, 0)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean onlyVisibleReferences(final LLVMValueRef value, final int depth) {
        final int operands = LLVMGetNumOperands(value);
        for (int k = 0; k < operands; k++) {
            final LLVMValueRef op = LLVMGetOperand(value, k);
            if (op == null || op.isNull() || LLVMValueIsBasicBlock(op) != 0) {
                continue;
            }
            if (LLVMIsAGlobalValue(op) != null) {
                if (isLocal(op) && !duplicable.contains(name(op))) {
                    return false;
                }
            } else if (LLVMIsAConstant(op) != null && LLVMGetNumOperands(op) > 0) {
                if (depth > 8 || !onlyVisibleReferences(op, depth + 1)) {
                    return false;
                }
            }
        }
        return true;
    }

    // -------------------------------------------------------
    // Per partition (own context, own thread)
    // -------------------------------------------------------

    /**
     * The number of partitions that are compiled at the same time: {@code nabu.llvm.codegenThreads}, at most
     * {@code partitions}; without the property as many as the memory of the machine allows
     * ({@link #threadsForMemory}).
     */
    static int codegenThreads(final int partitions, final int definedFunctions) {
        final String configured = System.getProperty("nabu.llvm.codegenThreads");
        if (configured != null) {
            try {
                return Math.max(1, Math.min(partitions, Integer.parseInt(configured.trim())));
            } catch (final NumberFormatException e) {
                // fall through to the default
            }
        }
        return Math.max(1, Math.min(partitions, threadsForMemory(physicalMemory(), definedFunctions)));
    }

    /** Bytes of memory that one partition in flight takes, per function of the program (the petstore: 3.5 GB for 200000). */
    private static final long BYTES_PER_FUNCTION = 16 * 1024L;

    /** The share of the physical memory that the code generation may use; the rest is for the system and this JVM. */
    private static final double MEMORY_SHARE = 0.5;

    /**
     * How many partitions fit in memory at the same time: the memory the code generation may use, less 1 GB for the
     * rest of the build, divided by what one partition takes (about 16 KB per function of the program, at least
     * 512 MB). The petstore (about 200000 functions) takes 15.6 GB with 4 partitions at once: 4 threads on a 32 GB
     * machine, 2 on 16 GB.
     */
    static int threadsForMemory(final long physicalBytes, final int definedFunctions) {
        if (physicalBytes <= 0) {
            return 2;
        }
        final long perPartition = Math.max(512L << 20, definedFunctions * BYTES_PER_FUNCTION);
        final long budget = (long) (physicalBytes * MEMORY_SHARE) - (1L << 30);
        return (int) Math.max(1, Math.min(64, budget / perPartition));
    }

    /** The physical memory of the machine in bytes; 0 when this JVM cannot tell. */
    private static long physicalMemory() {
        try {
            if (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
                    instanceof com.sun.management.OperatingSystemMXBean os) {
                return os.getTotalMemorySize();
            }
        } catch (final RuntimeException | LinkageError e) {
            // jdk.management is not there: unknown
        }
        return 0;
    }

    private void compilePartitions(final Path bitcodeFile,
                                   final String triple,
                                   final String pipeline,
                                   final List<Path> objectFiles) throws CompileException {
        // Every partition in flight holds its share of the program (functions, and the code generator's own data):
        // all partitions at once is the whole program again. -Dnabu.llvm.codegenThreads=1 compiles them one by one,
        // for a program that is too big for the memory of the machine.
        final int threads = codegenThreads(partitions, definedFunctions);
        System.err.println("[NativeLLVMBackend] code generation: " + threads + " of " + partitions
                + " partitions at a time (" + definedFunctions + " functions)");
        splitLock = new java.util.concurrent.Semaphore(splitThreads(threads));
        final ExecutorService pool = Executors.newFixedThreadPool(threads, r -> {
            final Thread t = new Thread(r, "nabu-llvm-codegen");
            t.setDaemon(true);
            return t;
        });
        try {
            final List<Future<?>> futures = new ArrayList<>();
            for (int p = 0; p < partitions; p++) {
                final int partition = p;
                futures.add(pool.submit(() -> {
                    compilePartition(partition, bitcodeFile, triple, pipeline, objectFiles.get(partition));
                    return null;
                }));
            }
            for (final Future<?> future : futures) {
                try {
                    future.get();
                } catch (final ExecutionException e) {
                    if (e.getCause() instanceof CompileException ce) {
                        throw ce;
                    }
                    throw new CompileException("Partitioned code generation failed: " + e.getCause());
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CompileException("Partitioned code generation interrupted");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Reading the bitcode of the whole program and removing what the partition does not own needs about the
     * size of the program: all partitions doing that at the same time hold N copies of it. One at a time; the
     * optimization and the code generation of the (small) remainders do run in parallel.
     */
    private java.util.concurrent.Semaphore splitLock = new java.util.concurrent.Semaphore(1);

    /**
     * How many partitions read and trim the whole program at the same time: {@code nabu.llvm.splitThreads}, or half
     * the code generation threads, at most 2. (The petstore at -O2 with 4 threads: one at a time 280 s for the
     * optimization and code generation and 13.0 GB; two 258 s and 15.0 GB; four 299 s and 17.3 GB, the partitions then
     * compete for the memory bandwidth.)
     */
    static int splitThreads(final int codegenThreads) {
        final Integer configured = Integer.getInteger("nabu.llvm.splitThreads");
        if (configured != null) {
            return Math.max(1, configured);
        }
        return Math.max(1, Math.min(2, codegenThreads / 2));
    }

    private void compilePartition(final int partition,
                                  final Path bitcodeFile,
                                  final String triple,
                                  final String pipeline,
                                  final Path objectFile) throws CompileException {
        final LLVMContextRef ctx = LLVMContextCreate();
        final LLVMModuleRef mod = new LLVMModuleRef();
        final LLVMMemoryBufferRef buffer = new LLVMMemoryBufferRef();
        try {
            final BytePointer bufferError = new BytePointer();
            if (LLVMCreateMemoryBufferWithContentsOfFile(
                    new BytePointer(bitcodeFile.toString()), buffer, bufferError) != 0) {
                throw new CompileException("Could not map " + bitcodeFile + ": " + bufferError.getString());
            }
            final long t0;
            final long t1;
            final long tp = System.nanoTime();
            splitLock.acquireUninterruptibly();
            final long tl = System.nanoTime();
            try {
                if (LLVMParseBitcodeInContext2(ctx, buffer, mod) != 0) {
                    throw new CompileException("Could not read the bitcode of partition " + partition);
                }
                t0 = System.nanoTime();
                if (TIMING) {
                    System.err.println("[NativeLLVMBackend] partition " + partition + ": waited for the split lock "
                            + (tl - tp) / 1_000_000L + " ms, parse " + (t0 - tl) / 1_000_000L + " ms");
                }
                keepPartition(mod, partition);
                t1 = System.nanoTime();
            } finally {
                splitLock.release();
            }

            final BytePointer err = new BytePointer();
            final LLVMTargetRef target = new LLVMTargetRef();
            if (LLVMGetTargetFromTriple(new BytePointer(triple), target, err) != 0) {
                throw new CompileException("Unknown target: " + err.getString());
            }
            final LLVMTargetMachineRef machine = LLVMCreateTargetMachine(
                    target, new BytePointer(triple),
                    new BytePointer("generic"), new BytePointer(""),
                    // Without optimization (--opt NONE) the code generator takes its fast path too (FastISel, fast
                    // register allocation): the build is much faster, the code slower.
                    pipeline == null ? LLVMCodeGenLevelNone : LLVMCodeGenLevelDefault,
                    LLVMRelocPIC, LLVMCodeModelDefault);
            try {
                if (pipeline != null) {
                    final int split = pipeline.indexOf(",default<");
                    final int cold;
                    if (NativeLLVMBackend.coldOptnone() && pipeline.startsWith("pgo-instr-use") && split > 0) {
                        // annotate with the profile first, then keep the optimizer away from the functions that never ran
                        NativeLLVMBackend.runPasses(mod, machine, pipeline.substring(0, split));
                        cold = NativeLLVMBackend.placeColdFunctions(ctx, mod, triple, true);
                        NativeLLVMBackend.runPasses(mod, machine, pipeline.substring(split + 1));
                    } else {
                        NativeLLVMBackend.runPasses(mod, machine, pipeline);
                        cold = NativeLLVMBackend.placeColdFunctions(ctx, mod, triple);
                    }
                    if (TIMING && cold > 0) {
                        System.err.println("[NativeLLVMBackend] partition " + partition + ": " + cold
                                + " functions the profile never entered go to a cold section");
                    }
                }
                final long t2 = System.nanoTime();
                if (LLVMTargetMachineEmitToFile(machine, mod,
                        new BytePointer(objectFile.toString()), LLVMObjectFile, err) != 0) {
                    throw new CompileException("Codegen failed (partition " + partition + "): "
                            + err.getString());
                }
                final long t3 = System.nanoTime();
                if (TIMING) {
                    System.err.println("[NativeLLVMBackend] partition " + partition + ": "
                            + countDefinedFunctions(mod) + " functions, split " + (t1 - t0) / 1_000_000L
                            + " ms, optimize " + (t2 - t1) / 1_000_000L + " ms, emit "
                            + (t3 - t2) / 1_000_000L + " ms");
                }
            } finally {
                LLVMDisposeTargetMachine(machine);
            }
        } finally {
            if (!buffer.isNull()) {
                LLVMDisposeMemoryBuffer(buffer);
            }
            if (!mod.isNull()) {
                LLVMDisposeModule(mod);
            }
            LLVMContextDispose(ctx);
        }
    }

    /** Turns everything another partition owns into declarations. */
    private void keepPartition(final LLVMModuleRef mod, final int partition) throws CompileException {
        final long k0 = System.nanoTime();
        final List<LLVMValueRef> foreignFunctions = new ArrayList<>();
        for (LLVMValueRef f = LLVMGetFirstFunction(mod); f != null && !f.isNull(); f = LLVMGetNextFunction(f)) {
            if (LLVMIsDeclaration(f) != 0) {
                continue;
            }
            final String name = name(f);
            if (functionOwnerByName.getOrDefault(name, 0) == partition) {
                continue;
            }
            final BitSet importedInto = imported.get(name);
            if (importedInto != null && importedInto.get(partition)) {
                LLVMSetLinkage(f, LLVMAvailableExternallyLinkage);
            } else {
                foreignFunctions.add(f);
            }
        }

        final List<LLVMValueRef> foreignLocals = new ArrayList<>();
        final List<LLVMValueRef> foreignGlobals = new ArrayList<>();
        for (LLVMValueRef g = LLVMGetFirstGlobal(mod); g != null && !g.isNull(); g = LLVMGetNextGlobal(g)) {
            if (LLVMIsDeclaration(g) != 0) {
                continue;
            }
            final String name = name(g);
            if (name.equals("llvm.global_ctors")) {
                if (partition != 0) {
                    foreignGlobals.add(g);
                }
                continue;
            }
            if (globalOwnerByName.getOrDefault(name, 0) == partition || duplicable.contains(name)) {
                continue;
            }
            foreignGlobals.add(g);
        }

        final long k1 = System.nanoTime();
        // First drop every foreign body and initializer, so that no foreign
        // definition still uses a local symbol of another partition.
        for (final LLVMValueRef f : foreignFunctions) {
            final LLVMValueRef declaration = toDeclaration(mod, f);
            if (isLocal(f)) {
                foreignLocals.add(declaration);
            }
            LLVMDeleteFunction(f);
        }
        final long k2 = System.nanoTime();
        for (final LLVMValueRef g : foreignGlobals) {
            LLVMSetInitializer(g, null);
            if (isLocal(g) || name(g).equals("llvm.global_ctors")) {
                foreignLocals.add(g);
            } else {
                LLVMSetLinkage(g, LLVMExternalLinkage);
            }
        }
        final long k3 = System.nanoTime();
        for (final LLVMValueRef local : foreignLocals) {
            final LLVMValueRef user = liveUser(local);
            if (user != null) {
                throw new CompileException("Partition " + partition + " still uses local symbol "
                        + name(local) + " of another partition (in " + describeUser(user) + ")");
            }
            if (name(local).startsWith("llvm.")) {
                // llvm.global_ctors is only allowed with its entries: it goes.
                LLVMReplaceAllUsesWith(local, LLVMGetPoison(LLVMTypeOf(local)));
                LLVMDeleteGlobal(local);
            } else {
                // Only dead constants (old initializers) still refer to it, and a declaration that nothing uses is
                // not in the object file. Deleting it is what is expensive: replacing its uses makes LLVM rebuild
                // every large table it was in, again for each symbol (17 s of the split of a petstore partition).
                // Default visibility: ELF writes a symbol for a hidden declaration, which the linker then misses.
                LLVMSetLinkage(local, LLVMExternalLinkage);
            }
        }
        if (TIMING) {
            final long k4 = System.nanoTime();
            System.err.println("[NativeLLVMBackend] partition " + partition + " keep: scan " + (k1 - k0) / 1_000_000L
                    + " ms, functions " + foreignFunctions.size() + " in " + (k2 - k1) / 1_000_000L
                    + " ms, globals " + foreignGlobals.size() + " in " + (k3 - k2) / 1_000_000L
                    + " ms, locals " + foreignLocals.size() + " in " + (k4 - k3) / 1_000_000L + " ms");
        }
    }

    /** Adds a declaration that replaces every use of {@code f}. */
    private static LLVMValueRef toDeclaration(final LLVMModuleRef mod, final LLVMValueRef f) {
        final String name = name(f);
        final int linkage = LLVMGetLinkage(f);
        final int visibility = LLVMGetVisibility(f);
        LLVMSetValueName2(f, "", 0);
        final LLVMValueRef declaration = LLVMAddFunction(mod, name, LLVMGlobalGetValueType(f));
        LLVMSetFunctionCallConv(declaration, LLVMGetFunctionCallConv(f));
        if (linkage != LLVMInternalLinkage && linkage != LLVMPrivateLinkage) {
            LLVMSetVisibility(declaration, visibility);
        }
        LLVMReplaceAllUsesWith(f, declaration);
        return declaration;
    }

    // -------------------------------------------------------
    // Helpers
    // -------------------------------------------------------

    /**
     * A user of {@code value} that is part of the module: an instruction, a
     * global, or a constant such a user refers to. Constants that nothing
     * uses any more (an initializer that was replaced) do not count.
     */
    private static LLVMValueRef liveUser(final LLVMValueRef value) {
        for (LLVMUseRef u = LLVMGetFirstUse(value); u != null && !u.isNull(); u = LLVMGetNextUse(u)) {
            final LLVMValueRef user = LLVMGetUser(u);
            if (LLVMIsAInstruction(user) != null || LLVMIsAGlobalValue(user) != null) {
                return user;
            }
            final LLVMValueRef live = liveUser(user);
            if (live != null) {
                return live;
            }
        }
        return null;
    }

    private static String describeUser(final LLVMValueRef user) {
        if (LLVMIsAInstruction(user) != null) {
            return "function " + name(LLVMGetBasicBlockParent(LLVMGetInstructionParent(user)));
        }
        return "global " + name(user);
    }

    private static boolean isLocal(final LLVMValueRef global) {
        final int linkage = LLVMGetLinkage(global);
        return linkage == LLVMInternalLinkage || linkage == LLVMPrivateLinkage;
    }

    private static String name(final LLVMValueRef value) {
        final BytePointer name = LLVMGetValueName2(value, new SizeTPointer(1));
        return name == null || name.isNull() ? "" : name.getString();
    }
}
