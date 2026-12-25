package handoff;

import java.util.*;

/** Minimal JSON parser/writer (standard library only; no external dependency).
 *  Parses into Map/List/String/Long/Double/Boolean/null. Rejects trailing garbage. */
final class Json {
    private final String s; private int i;
    private Json(String s) { this.s = s; }

    static Object parse(String text) {
        Json j = new Json(text);
        j.ws();
        Object v = j.value();
        j.ws();
        if (j.i != j.s.length()) throw new IllegalArgumentException("trailing data at " + j.i);
        return v;
    }

    private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
    private char peek() {
        if (i >= s.length()) throw new IllegalArgumentException("unexpected end of JSON");
        return s.charAt(i);
    }
    private void expect(char c) {
        if (peek() != c) throw new IllegalArgumentException("expected '" + c + "' at " + i);
        i++;
    }
    private Object value() {
        char c = peek();
        return switch (c) {
            case '{' -> object();
            case '[' -> array();
            case '"' -> string();
            case 't' -> { lit("true"); yield Boolean.TRUE; }
            case 'f' -> { lit("false"); yield Boolean.FALSE; }
            case 'n' -> { lit("null"); yield null; }
            default -> number();
        };
    }
    private void lit(String w) {
        if (!s.startsWith(w, i)) throw new IllegalArgumentException("bad literal at " + i);
        i += w.length();
    }
    private Map<String, Object> object() {
        expect('{'); ws();
        Map<String, Object> m = new LinkedHashMap<>();
        if (peek() == '}') { i++; return m; }
        while (true) {
            ws(); String k = string(); ws(); expect(':'); ws();
            m.put(k, value()); ws();
            char c = peek(); i++;
            if (c == '}') return m;
            if (c != ',') throw new IllegalArgumentException("expected ',' at " + (i - 1));
        }
    }
    private List<Object> array() {
        expect('['); ws();
        List<Object> l = new ArrayList<>();
        if (peek() == ']') { i++; return l; }
        while (true) {
            ws(); l.add(value()); ws();
            char c = peek(); i++;
            if (c == ']') return l;
            if (c != ',') throw new IllegalArgumentException("expected ',' at " + (i - 1));
        }
    }
    private String string() {
        expect('"');
        StringBuilder b = new StringBuilder();
        while (true) {
            if (i >= s.length()) throw new IllegalArgumentException("unterminated string");
            char c = s.charAt(i++);
            if (c == '"') return b.toString();
            if (c == '\\') {
                char e = s.charAt(i++);
                switch (e) {
                    case '"' -> b.append('"');
                    case '\\' -> b.append('\\');
                    case '/' -> b.append('/');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                    default -> throw new IllegalArgumentException("bad escape \\" + e);
                }
            } else b.append(c);
        }
    }
    private Object number() {
        int start = i;
        while (i < s.length() && "-+0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
        String n = s.substring(start, i);
        try { return Long.parseLong(n); }
        catch (NumberFormatException e) {
            try { return Double.parseDouble(n); }
            catch (NumberFormatException e2) { throw new IllegalArgumentException("bad number: " + n); }
        }
    }

    static String write(Object v) { StringBuilder b = new StringBuilder(); write(v, b, 0); return b.toString(); }
    private static void write(Object v, StringBuilder b, int indent) {
        if (v == null) b.append("null");
        else if (v instanceof String str) quote(str, b);
        else if (v instanceof Number || v instanceof Boolean) b.append(v);
        else if (v instanceof Map<?, ?> m) {
            if (m.isEmpty()) { b.append("{}"); return; }
            b.append("{\n");
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) b.append(",\n"); first = false;
                b.append("  ".repeat(indent + 1)); quote(String.valueOf(e.getKey()), b); b.append(": ");
                write(e.getValue(), b, indent + 1);
            }
            b.append("\n").append("  ".repeat(indent)).append("}");
        } else if (v instanceof List<?> l) {
            if (l.isEmpty()) { b.append("[]"); return; }
            b.append("[\n");
            boolean first = true;
            for (Object e : l) {
                if (!first) b.append(",\n"); first = false;
                b.append("  ".repeat(indent + 1)); write(e, b, indent + 1);
            }
            b.append("\n").append("  ".repeat(indent)).append("]");
        } else throw new IllegalArgumentException("not JSON-writable: " + v.getClass());
    }
    private static void quote(String s, StringBuilder b) {
        b.append('"');
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
            }
        }
        b.append('"');
    }
}
