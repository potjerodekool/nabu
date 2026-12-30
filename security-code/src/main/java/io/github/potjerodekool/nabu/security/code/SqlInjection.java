package io.github.potjerodekool.nabu.security.code;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The rule {@code nabu.sql-injection}: request input that becomes the text of a query, <b>within one method</b>. Input that goes through another
 * method, a lambda included, is not followed, so that finding nothing does not mean that there is nothing.
 */
final class SqlInjection {

    static final String RULE = "nabu.sql-injection";

    /** A query built from input: where, which call and from what. {@code occurrence} counts the calls of the same method in this method. */
    record Flow(AnalyzedMethod method, AbstractInsnNode instruction, String sink, int occurrence, Set<String> sources) {
    }

    private static final Set<String> REQUEST_ANNOTATIONS = Set.of(
            "org.springframework.web.bind.annotation.RequestParam", "org.springframework.web.bind.annotation.PathVariable",
            "org.springframework.web.bind.annotation.RequestBody", "org.springframework.web.bind.annotation.RequestHeader",
            "jakarta.ws.rs.QueryParam", "jakarta.ws.rs.PathParam", "javax.ws.rs.QueryParam", "javax.ws.rs.PathParam");

    private static final Set<String> REQUESTS = Set.of("jakarta/servlet/http/HttpServletRequest", "javax/servlet/http/HttpServletRequest");

    /** Types whose value cannot carry a piece of SQL. */
    private static final Set<String> HARMLESS = Set.of("java/lang/Boolean", "java/lang/Byte", "java/lang/Short", "java/lang/Integer",
            "java/lang/Long", "java/lang/Float", "java/lang/Double", "java/math/BigInteger", "java/math/BigDecimal", "java/util/UUID",
            "java/time/LocalDate", "java/time/LocalDateTime", "java/time/Instant");

    private static final Set<String> BUILDERS = Set.of("java/lang/StringBuilder", "java/lang/StringBuffer");

    private SqlInjection() {
    }

    /** Whether a call of this method takes the text of a query as its first argument. */
    private static boolean isSink(final String owner, final String name, final String descriptor) {
        final var arguments = Type.getArgumentTypes(descriptor);
        if (arguments.length == 0 || !arguments[0].getDescriptor().equals("Ljava/lang/String;")) {
            return false;
        }
        return switch (owner) {
            case "java/sql/Statement", "java/sql/PreparedStatement", "java/sql/CallableStatement" ->
                    name.startsWith("execute") || name.equals("addBatch");
            case "java/sql/Connection" -> name.equals("prepareStatement") || name.equals("prepareCall");
            case "jakarta/persistence/EntityManager", "javax/persistence/EntityManager" -> name.equals("createQuery") || name.equals("createNativeQuery");
            case "org/springframework/jdbc/core/JdbcTemplate", "org/springframework/jdbc/core/JdbcOperations",
                 "org/springframework/jdbc/core/namedparam/NamedParameterJdbcTemplate",
                 "org/springframework/jdbc/core/namedparam/NamedParameterJdbcOperations" ->
                    name.startsWith("query") || name.equals("update") || name.equals("execute") || name.equals("batchUpdate");
            default -> false;
        };
    }

    static List<Flow> analyze(final AnalyzedMethod method) throws AnalyzerException {
        if (method.node().instructions.size() == 0) {
            return List.of();
        }
        // a field that the method writes with input and reads again: analysed until no field is added
        final var fields = new HashSet<String>();
        while (true) {
            final int before = fields.size();
            final var interpreter = new TaintInterpreter(method, fields);
            final Frame<Taint>[] frames = new Analyzer<Taint>(interpreter) {
                @Override
                protected Frame<Taint> newFrame(final int locals, final int stack) {
                    return new TaintFrame(locals, stack);
                }

                @Override
                protected Frame<Taint> newFrame(final Frame<? extends Taint> frame) {
                    return new TaintFrame(frame);
                }
            }.analyze(method.owner().node().name, method.node());
            if (fields.size() == before) {
                return flows(method, frames);
            }
        }
    }

    private static List<Flow> flows(final AnalyzedMethod method, final Frame<Taint>[] frames) {
        final var result = new ArrayList<Flow>();
        final var occurrences = new HashMap<String, Integer>();
        final var instructions = method.node().instructions;
        for (int i = 0; i < instructions.size(); i++) {
            if (!(instructions.get(i) instanceof MethodInsnNode call) || !isSink(call.owner, call.name, call.desc)) {
                continue;
            }
            final var sink = call.owner.replace('/', '.') + "." + call.name + call.desc;
            final int occurrence = occurrences.merge(sink, 1, Integer::sum);
            final var frame = frames[i];
            if (frame == null) {
                continue; // code that cannot be reached
            }
            // the query is the first argument; on the stack each argument is one value, whatever its size
            final var query = frame.getStack(frame.getStackSize() - Type.getArgumentTypes(call.desc).length);
            if (query.tainted()) {
                result.add(new Flow(method, call, sink, occurrence, query.sources()));
            }
        }
        return result;
    }

    /** A frame in which putting input into a builder or an array is seen by everything that refers to it. */
    private static final class TaintFrame extends Frame<Taint> {

        TaintFrame(final int locals, final int stack) {
            super(locals, stack);
        }

        TaintFrame(final Frame<? extends Taint> frame) {
            super(frame);
        }

        @Override
        public void execute(final AbstractInsnNode instruction, final Interpreter<Taint> interpreter) throws AnalyzerException {
            Set<Integer> changed = Set.of();
            Set<String> added = Set.of();
            if (instruction instanceof MethodInsnNode call && BUILDERS.contains(call.owner)
                    && (call.name.equals("append") || call.name.equals("insert"))) {
                final int count = Type.getArgumentTypes(call.desc).length;
                final var receiver = getStack(getStackSize() - count - 1);
                for (int i = 0; i < count; i++) {
                    added = Taint.union(added, getStack(getStackSize() - 1 - i).sources());
                }
                changed = receiver.objects();
            } else if (instruction.getOpcode() == Opcodes.AASTORE) {
                changed = getStack(getStackSize() - 3).objects();
                added = getStack(getStackSize() - 1).sources();
            }
            super.execute(instruction, interpreter);
            if (!added.isEmpty() && !changed.isEmpty()) {
                for (int i = 0; i < getLocals(); i++) {
                    if (getLocal(i) != null && !java.util.Collections.disjoint(getLocal(i).objects(), changed)) {
                        setLocal(i, getLocal(i).with(added));
                    }
                }
                // the stack has no setter: take it off and put it back
                final var stack = new ArrayList<Taint>();
                while (getStackSize() > 0) {
                    stack.add(pop());
                }
                for (int i = stack.size() - 1; i >= 0; i--) {
                    final var value = stack.get(i);
                    push(java.util.Collections.disjoint(value.objects(), changed) ? value : value.with(added));
                }
            }
        }
    }

    private static final class TaintInterpreter extends Interpreter<Taint> {

        private final AnalyzedMethod method;
        private final Set<String> fields;
        /** local slot of a parameter to the input it is */
        private final Map<Integer, String> parameters = new HashMap<>();

        TaintInterpreter(final AnalyzedMethod method, final Set<String> fields) {
            super(Opcodes.ASM9);
            this.method = method;
            this.fields = fields;
            final var types = Type.getArgumentTypes(method.descriptor());
            final var annotations = method.parameterAnnotations();
            int slot = (method.node().access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
            for (int i = 0; i < types.length; i++) {
                final var source = annotations.get(i).stream().filter(REQUEST_ANNOTATIONS::contains).findFirst();
                if (source.isPresent() && canCarryText(types[i])) {
                    parameters.put(slot, "@" + source.get().substring(source.get().lastIndexOf('.') + 1) + " parameter " + (i + 1));
                }
                slot += types[i].getSize();
            }
        }

        private static boolean canCarryText(final Type type) {
            return type.getSort() == Type.ARRAY || type.getSort() == Type.OBJECT && !HARMLESS.contains(type.getInternalName());
        }

        @Override
        public Taint newValue(final Type type) {
            if (type == Type.VOID_TYPE) {
                return null;
            }
            return Taint.clean(type == null ? 1 : type.getSize());
        }

        @Override
        public Taint newParameterValue(final boolean isInstanceMethod, final int local, final Type type) {
            final var source = parameters.get(local);
            // a parameter is an object of its own (a negative number), so that filling it is seen
            return new Taint(type.getSize(), source == null ? Set.of() : Set.of(source), Set.of(-1 - local));
        }

        @Override
        public Taint newOperation(final AbstractInsnNode instruction) {
            return switch (instruction.getOpcode()) {
                case Opcodes.LCONST_0, Opcodes.LCONST_1, Opcodes.DCONST_0, Opcodes.DCONST_1 -> Taint.TWO;
                case Opcodes.LDC -> {
                    final var constant = ((LdcInsnNode) instruction).cst;
                    yield Taint.clean(constant instanceof Long || constant instanceof Double ? 2 : 1);
                }
                case Opcodes.NEW -> allocation(instruction);
                case Opcodes.GETSTATIC -> read((FieldInsnNode) instruction, Set.of());
                default -> Taint.ONE;
            };
        }

        private Taint allocation(final AbstractInsnNode instruction) {
            return new Taint(1, Set.of(), Set.of(method.node().instructions.indexOf(instruction)));
        }

        private Taint read(final FieldInsnNode field, final Set<String> ofTheObject) {
            var sources = ofTheObject;
            final var key = field.owner + "." + field.name;
            if (fields.contains(key)) {
                sources = Taint.union(sources, Set.of("field " + field.name));
            }
            final var type = Type.getType(field.desc);
            return new Taint(type.getSize(), canCarryText(type) ? sources : Set.of(), Set.of());
        }

        @Override
        public Taint copyOperation(final AbstractInsnNode instruction, final Taint value) {
            return value;
        }

        @Override
        public Taint unaryOperation(final AbstractInsnNode instruction, final Taint value) {
            return switch (instruction.getOpcode()) {
                case Opcodes.CHECKCAST -> value;
                case Opcodes.GETFIELD -> read((FieldInsnNode) instruction, value.sources());
                case Opcodes.PUTSTATIC -> {
                    write((FieldInsnNode) instruction, value);
                    yield null;
                }
                case Opcodes.NEWARRAY, Opcodes.ANEWARRAY -> allocation(instruction);
                case Opcodes.LNEG, Opcodes.DNEG, Opcodes.I2L, Opcodes.I2D, Opcodes.F2L, Opcodes.F2D, Opcodes.L2D, Opcodes.D2L -> Taint.TWO;
                default -> Taint.ONE;
            };
        }

        private void write(final FieldInsnNode field, final Taint value) {
            if (value.tainted()) {
                fields.add(field.owner + "." + field.name);
            }
        }

        @Override
        public Taint binaryOperation(final AbstractInsnNode instruction, final Taint first, final Taint second) {
            return switch (instruction.getOpcode()) {
                case Opcodes.AALOAD -> new Taint(1, first.sources(), Set.of());
                case Opcodes.PUTFIELD -> {
                    write((FieldInsnNode) instruction, second);
                    yield null;
                }
                case Opcodes.LALOAD, Opcodes.DALOAD, Opcodes.LADD, Opcodes.DADD, Opcodes.LSUB, Opcodes.DSUB, Opcodes.LMUL, Opcodes.DMUL,
                     Opcodes.LDIV, Opcodes.DDIV, Opcodes.LREM, Opcodes.DREM, Opcodes.LSHL, Opcodes.LSHR, Opcodes.LUSHR, Opcodes.LAND,
                     Opcodes.LOR, Opcodes.LXOR -> Taint.TWO;
                default -> Taint.ONE;
            };
        }

        @Override
        public Taint ternaryOperation(final AbstractInsnNode instruction, final Taint first, final Taint second, final Taint third) {
            return null;
        }

        @Override
        public Taint naryOperation(final AbstractInsnNode instruction, final List<? extends Taint> values) {
            if (instruction instanceof MethodInsnNode call) {
                return call(call, values);
            }
            if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                final var type = Type.getReturnType(dynamic.desc);
                // "a" + b is a call of StringConcatFactory
                final var sources = dynamic.bsm.getOwner().equals("java/lang/invoke/StringConcatFactory") ? all(values) : Set.<String>of();
                return new Taint(type.getSize(), sources, Set.of());
            }
            return Taint.ONE; // a new multidimensional array
        }

        private Taint call(final MethodInsnNode call, final List<? extends Taint> values) {
            final var type = Type.getReturnType(call.desc);
            if (type == Type.VOID_TYPE) {
                return null;
            }
            final var result = type.getSize();
            if (REQUESTS.contains(call.owner) && (call.name.equals("getParameter") || call.name.equals("getHeader"))) {
                return new Taint(1, Set.of("HttpServletRequest." + call.name), Set.of());
            }
            if (BUILDERS.contains(call.owner) && (call.name.equals("append") || call.name.equals("insert"))) {
                return values.get(0).with(all(values)); // the builder itself
            }
            final boolean text = type.getSort() == Type.OBJECT || type.getSort() == Type.ARRAY;
            if (!text || type.getSort() == Type.OBJECT && HARMLESS.contains(type.getInternalName())) {
                return Taint.clean(result);
            }
            // String.format and the like, and what a String or a builder gives back
            if (call.owner.equals("java/lang/String") || BUILDERS.contains(call.owner)) {
                return new Taint(result, all(values), Set.of());
            }
            // what an object of the request gives back is of the request: the name of a body, for instance
            if (call.getOpcode() != Opcodes.INVOKESTATIC && !values.isEmpty()) {
                return new Taint(result, values.get(0).sources(), Set.of());
            }
            return Taint.clean(result);
        }

        private static Set<String> all(final List<? extends Taint> values) {
            final var sources = new TreeSet<String>();
            values.forEach(v -> sources.addAll(v.sources()));
            return Set.copyOf(sources);
        }

        @Override
        public void returnOperation(final AbstractInsnNode instruction, final Taint value, final Taint expected) {
            // what a method returns is not followed: the rule stays within one method
        }

        @Override
        public Taint merge(final Taint first, final Taint second) {
            if (first.equals(second)) {
                return first;
            }
            // Taint.ONE where the sizes differ: the slot is used again for another kind of value
            final var size = Math.min(first.size(), second.size());
            final var merged = new Taint(size, Taint.union(first.sources(), second.sources()), Taint.union(first.objects(), second.objects()));
            return merged.equals(first) ? first : merged;
        }
    }
}
