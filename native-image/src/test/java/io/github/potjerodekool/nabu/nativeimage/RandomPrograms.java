package io.github.potjerodekool.nabu.nativeimage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Random Java programs that compute with every primitive type: the same seed gives the same sources. Each program folds every value that it
 * assigns into its result, so one wrong intermediate value shows. All of them are in one jar, with a main class that runs them.
 *
 * <pre>
 * java app.Main             prints "&lt;number&gt; &lt;result&gt;" of every program
 * java app.Main &lt;number&gt;    prints every value that this program assigns, with the number of the statement
 * </pre>
 */
final class RandomPrograms {

    private enum Type {
        BOOLEAN("boolean"), BYTE("byte"), SHORT("short"), CHAR("char"), INT("int"), LONG("long"), FLOAT("float"), DOUBLE("double");

        private final String java;

        Type(final String java) {
            this.java = java;
        }
    }

    private static final int VARIABLES = 3;
    private static final int STATEMENTS = 40;
    private static final int DEPTH = 3;

    private final Random random;
    private final StringBuilder body = new StringBuilder();
    private int statement;
    private int loops;

    private RandomPrograms(final Random random) {
        this.random = random;
    }

    /** The sources of {@code count} programs and the main class, by file name. */
    static Map<String, String> generate(final long seed, final int count) {
        final var sources = new LinkedHashMap<String, String>();
        final var calls = new StringBuilder();
        for (int i = 0; i < count; i++) {
            // a seed of its own per program: the program with a number is the same whatever the count is
            sources.put("app/P" + i + ".java", new RandomPrograms(new Random(seed * 1_000_003L + i)).program(i));
            calls.append("            case ").append(i).append(" -> app.P").append(i).append(".run();\n");
        }
        sources.put("app/Main.java", "package app;\n\npublic class Main {\n"
                + "    static boolean trace;\n    static long hash;\n\n"
                + "    static void fold(int at, long value) {\n        hash = hash * 1_000_003L + value;\n"
                + "        if (trace) {\n            System.out.println(at + \" \" + value);\n        }\n    }\n\n"
                + "    static void run(int program) {\n        hash = 17;\n        try {\n            switch (program) {\n"
                + calls.toString().replace("            case", "                case")
                + "                default -> {\n                }\n            }\n"
                + "        } catch (RuntimeException e) {\n            fold(-1, e.getClass().getName().hashCode());\n        }\n    }\n\n"
                + "    public static void main(String[] args) {\n"
                + "        if (args.length > 0) {\n            trace = true;\n            run(Integer.parseInt(args[0]));\n            return;\n        }\n"
                + "        for (int i = 0; i < " + count + "; i++) {\n            run(i);\n            System.out.println(i + \" \" + hash);\n        }\n    }\n}\n");
        return sources;
    }

    private String program(final int number) {
        // the values come out of arrays that are not final, so that javac does not compute the program itself
        final var declarations = new StringBuilder();
        for (final var type : Type.values()) {
            final var values = new StringBuilder();
            for (int i = 0; i < VARIABLES; i++) {
                values.append(i == 0 ? "" : ", ").append(literal(type));
            }
            declarations.append("    static ").append(type.java).append("[] ").append(initials(type)).append(" = {").append(values).append("};\n");
        }
        for (final var type : Type.values()) {
            for (int i = 0; i < VARIABLES; i++) {
                body.append("        ").append(type.java).append(' ').append(variable(type, i)).append(" = ").append(initials(type)).append('[')
                        .append(i).append("];\n");
            }
        }
        for (int i = 0; i < STATEMENTS; i++) {
            statement(2, 0);
        }
        return "package app;\n\nfinal class P" + number + " {\n" + declarations + "\n    static void run() {\n" + body + "    }\n}\n";
    }

    private static String initials(final Type type) {
        return type.java + "s";
    }

    private static String variable(final Type type, final int i) {
        return type.java.charAt(0) + "" + type.java.charAt(1) + i;
    }

    private String variable(final Type type) {
        return variable(type, random.nextInt(VARIABLES));
    }

    private Type type() {
        return Type.values()[random.nextInt(Type.values().length)];
    }

    private String pick(final String... choices) {
        return choices[random.nextInt(choices.length)];
    }

    private void line(final int indent, final String text) {
        body.append("    ".repeat(indent)).append(text).append('\n');
    }

    private void fold(final int indent, final Type type, final String variable) {
        final var value = switch (type) {
            case BOOLEAN -> variable + " ? 1 : 0";
            case FLOAT -> "Float.floatToIntBits(" + variable + ")";
            case DOUBLE -> "Double.doubleToLongBits(" + variable + ")";
            default -> variable;
        };
        line(indent, "Main.fold(" + (statement++) + ", " + value + ");");
    }

    private void statement(final int indent, final int nesting) {
        final var type = type();
        final var target = variable(type);
        switch (random.nextInt(nesting < 2 ? 10 : 7)) {
            case 0, 1, 2 -> {
                line(indent, target + " = " + expression(type, DEPTH) + ";");
                fold(indent, type, target);
            }
            case 3 -> {
                if (type == Type.BOOLEAN) {
                    line(indent, target + " " + pick("&=", "|=", "^=") + " " + expression(type, 2) + ";");
                } else if (type == Type.FLOAT || type == Type.DOUBLE) {
                    line(indent, target + " " + pick("+=", "-=", "*=", "/=", "%=") + " " + expression(numeric(), 2) + ";");
                } else {
                    // no division here: it throws on zero, which is tried in a statement of its own
                    line(indent, target + " " + pick("+=", "-=", "*=", "&=", "|=", "^=", "<<=", ">>=", ">>>=") + " " + expression(integral(), 2) + ";");
                }
                fold(indent, type, target);
            }
            case 4 -> {
                if (type == Type.BOOLEAN) {
                    line(indent, target + " = !" + target + ";");
                } else {
                    line(indent, pick(target + "++;", target + "--;", "++" + target + ";", "--" + target + ";"));
                }
                fold(indent, type, target);
            }
            case 5 -> {
                // division and remainder as Java has them: by zero it throws, MIN_VALUE / -1 overflows
                final var wide = random.nextBoolean() ? Type.INT : Type.LONG;
                final var result = variable(wide);
                line(indent, "try {");
                line(indent + 1, result + " = " + expression(wide, 2) + " " + pick("/", "%") + " " + expression(wide, 1) + ";");
                line(indent, "} catch (ArithmeticException e) {");
                line(indent + 1, result + " = " + random.nextInt(100) + ";");
                line(indent, "}");
                fold(indent, wide, result);
            }
            case 6 -> {
                // the text of a value: the formatting of numbers
                line(indent, "Main.fold(" + (statement++) + ", String.valueOf(" + target + ").hashCode());");
            }
            case 7 -> {
                line(indent, "if (" + expression(Type.BOOLEAN, 2) + ") {");
                statement(indent + 1, nesting + 1);
                line(indent, "} else {");
                statement(indent + 1, nesting + 1);
                line(indent, "}");
            }
            case 8 -> {
                final var counter = "i" + (loops++);
                line(indent, "for (int " + counter + " = 0; " + counter + " < " + (1 + random.nextInt(5)) + "; " + counter + "++) {");
                statement(indent + 1, nesting + 1);
                statement(indent + 1, nesting + 1);
                line(indent, "}");
            }
            default -> {
                line(indent, "switch (" + expression(Type.INT, 2) + " & 7) {");
                for (final var label : List.of("case 0 ->", "case 1, 2 ->", "case 5 ->", "default ->")) {
                    line(indent + 1, label + " {");
                    statement(indent + 2, nesting + 1);
                    line(indent + 1, "}");
                }
                line(indent, "}");
            }
        }
    }

    private Type integral() {
        return new Type[]{Type.BYTE, Type.SHORT, Type.CHAR, Type.INT, Type.LONG}[random.nextInt(5)];
    }

    private Type numeric() {
        return random.nextInt(7) < 5 ? integral() : random.nextBoolean() ? Type.FLOAT : Type.DOUBLE;
    }

    /** An expression of this type. */
    private String expression(final Type type, final int depth) {
        if (depth == 0 || random.nextInt(4) == 0) {
            return random.nextInt(4) == 0 ? literal(type) : variable(type);
        }
        final int d = depth - 1;
        if (type == Type.BOOLEAN) {
            return switch (random.nextInt(4)) {
                case 0 -> "(!" + expression(type, d) + ")";
                case 1 -> "(" + expression(type, d) + " " + pick("&&", "||", "&", "|", "^", "==", "!=") + " " + expression(type, d) + ")";
                default -> "(" + expression(numeric(), d) + " " + pick("<", "<=", ">", ">=", "==", "!=") + " " + expression(numeric(), d) + ")";
            };
        }
        if (random.nextInt(8) == 0) {
            return "(" + expression(Type.BOOLEAN, d) + " ? " + expression(type, d) + " : " + expression(type, d) + ")";
        }
        return switch (type) {
            case BYTE, SHORT, CHAR -> "((" + type.java + ") " + expression(numeric(), d) + ")";
            case INT, LONG -> integer(type, d);
            default -> floating(type, d);
        };
    }

    private String integer(final Type type, final int d) {
        final var box = type == Type.INT ? "Integer" : "Long";
        return switch (random.nextInt(9)) {
            case 0 -> "((" + type.java + ") " + expression(numeric(), d) + ")";
            case 1 -> "(" + pick("-", "~") + "(" + expression(type, d) + "))";
            case 2 -> "(" + expression(type, d) + " " + pick("<<", ">>", ">>>") + " " + expression(integral(), d) + ")";
            case 3 -> "Math." + pick("min", "max", "floorDiv", "floorMod") + "(" + expression(type, d) + ", (" + expression(type, d) + ") | 1)";
            case 4 -> "Math.abs(" + expression(type, d) + ")";
            case 5 -> box + "." + pick("reverse", "reverseBytes", "highestOneBit") + "(" + expression(type, d) + ")";
            case 6 -> type == Type.INT ? "Long." + pick("bitCount", "numberOfLeadingZeros", "numberOfTrailingZeros") + "(" + expression(Type.LONG, d) + ")"
                    : "Long.rotateLeft(" + expression(type, d) + ", " + expression(Type.INT, d) + ")";
            default -> "(" + expression(type, d) + " " + pick("+", "-", "*", "&", "|", "^") + " " + expression(type, d) + ")";
        };
    }

    private String floating(final Type type, final int d) {
        return switch (random.nextInt(6)) {
            case 0 -> "((" + type.java + ") " + expression(numeric(), d) + ")";
            case 1 -> "(-(" + expression(type, d) + "))";
            case 2 -> "((" + type.java + ") Math." + pick("sqrt", "rint", "floor", "ceil") + "(" + expression(type, d) + "))";
            case 3 -> "Math." + pick("min", "max") + "(" + expression(type, d) + ", " + expression(type, d) + ")";
            default -> "(" + expression(type, d) + " " + pick("+", "-", "*", "/", "%") + " " + expression(type, d) + ")";
        };
    }

    /** Often a value at an edge of the type. */
    private String literal(final Type type) {
        return switch (type) {
            case BOOLEAN -> pick("true", "false");
            case BYTE -> "(byte) " + pick("0", "1", "-1", "127", "-128", Integer.toString(random.nextInt()));
            case SHORT -> "(short) " + pick("0", "1", "-1", "32767", "-32768", Integer.toString(random.nextInt()));
            case CHAR -> "(char) " + pick("0", "1", "65535", "32768", Integer.toString(random.nextInt()));
            case INT -> pick("0", "1", "(-1)", "Integer.MAX_VALUE", "Integer.MIN_VALUE", "31", "32", "(" + random.nextInt() + ")");
            case LONG -> pick("0L", "1L", "(-1L)", "Long.MAX_VALUE", "Long.MIN_VALUE", "63L", "(" + random.nextLong() + "L)");
            case FLOAT -> pick("0.0f", "(-0.0f)", "1.5f", "Float.NaN", "Float.POSITIVE_INFINITY", "Float.NEGATIVE_INFINITY", "Float.MIN_VALUE",
                    "Float.MAX_VALUE", "2.14748365E9f", "(" + (random.nextFloat() - 0.5f) * 1000 + "f)");
            case DOUBLE -> pick("0.0", "(-0.0)", "0.1", "Double.NaN", "Double.POSITIVE_INFINITY", "Double.NEGATIVE_INFINITY", "Double.MIN_VALUE",
                    "Double.MAX_VALUE", "9.223372036854775807E18", "(" + (random.nextDouble() - 0.5) * 1e6 + ")");
        };
    }
}
