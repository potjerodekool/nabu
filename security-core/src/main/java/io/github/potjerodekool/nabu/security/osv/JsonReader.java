package io.github.potjerodekool.nabu.security.osv;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A JSON reader (the module has no JSON library); a text that is not JSON is an IllegalArgumentException: objects, arrays, strings, numbers, true, false, null. */
public final class JsonReader {

    private final String text;
    private int pos;

    private JsonReader(final String text) {
        this.text = text;
    }

    public static Object parse(final String text) {
        final var p = new JsonReader(text);
        try {
            p.skip();
            final var value = p.value();
            p.skip();
            if (p.pos != text.length()) {
                throw p.error("trailing text");
            }
            return value;
        } catch (final IndexOutOfBoundsException | NumberFormatException e) {
            throw new IllegalArgumentException("not JSON (the text ends too soon or has a bad number) at " + p.pos);
        }
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> object(final Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> array(final Object o) {
        return (List<Object>) o;
    }

    private Object value() {
        if (pos >= text.length()) {
            throw error("end of text");
        }
        final char c = text.charAt(pos);
        if (c == '{') {
            return object();
        } else if (c == '[') {
            return array();
        } else if (c == '"') {
            return string();
        } else if (text.startsWith("true", pos)) {
            pos += 4;
            return Boolean.TRUE;
        } else if (text.startsWith("false", pos)) {
            pos += 5;
            return Boolean.FALSE;
        } else if (text.startsWith("null", pos)) {
            pos += 4;
            return null;
        }
        return number();
    }

    private Map<String, Object> object() {
        final var map = new LinkedHashMap<String, Object>();
        pos++;
        skip();
        if (text.charAt(pos) == '}') {
            pos++;
            return map;
        }
        while (true) {
            skip();
            final String key = string();
            skip();
            expect(':');
            skip();
            if (map.put(key, value()) != null && false) {
                throw error("duplicate key");
            }
            skip();
            if (text.charAt(pos) == ',') {
                pos++;
            } else {
                expect('}');
                return map;
            }
        }
    }

    private List<Object> array() {
        final var list = new ArrayList<Object>();
        pos++;
        skip();
        if (text.charAt(pos) == ']') {
            pos++;
            return list;
        }
        while (true) {
            skip();
            list.add(value());
            skip();
            if (text.charAt(pos) == ',') {
                pos++;
            } else {
                expect(']');
                return list;
            }
        }
    }

    private String string() {
        expect('"');
        final var sb = new StringBuilder();
        while (true) {
            final char c = text.charAt(pos++);
            if (c == '"') {
                return sb.toString();
            } else if (c == '\\') {
                final char e = text.charAt(pos++);
                switch (e) {
                    case '"', '\\', '/' -> sb.append(e);
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'u' -> {
                        sb.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw error("bad escape");
                }
            } else if (c < 0x20) {
                throw error("control character in a string");
            } else {
                sb.append(c);
            }
        }
    }

    private Object number() {
        final int start = pos;
        while (pos < text.length() && "+-.0123456789eE".indexOf(text.charAt(pos)) >= 0) {
            pos++;
        }
        if (start == pos) {
            throw error("value expected");
        }
        final String s = text.substring(start, pos);
        return s.contains(".") || s.contains("e") || s.contains("E") ? (Object) Double.valueOf(s) : (Object) Long.valueOf(s);
    }

    private void expect(final char c) {
        if (pos >= text.length() || text.charAt(pos) != c) {
            throw error("'" + c + "' expected");
        }
        pos++;
    }

    private void skip() {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
    }

    private IllegalArgumentException error(final String what) {
        return new IllegalArgumentException(what + " at " + pos);
    }
}
