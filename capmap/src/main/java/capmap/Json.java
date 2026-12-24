package capmap;

import java.util.*;

/** Just enough JSON to write flow files and read Actuator output, so there is no library to approve. */
final class Json {
    static String write(Object o) { StringBuilder b = new StringBuilder(); write(o, b, ""); return b.append('\n').toString(); }
    private static void write(Object o, StringBuilder b, String in) {
        if (o instanceof Map<?, ?> m) {
            if (m.isEmpty()) { b.append("{}"); return; }
            b.append("{\n"); int i = 0;
            for (var e : m.entrySet()) { b.append(in).append("  "); str(String.valueOf(e.getKey()), b); b.append(": "); write(e.getValue(), b, in + "  "); b.append(++i < m.size() ? ",\n" : "\n"); }
            b.append(in).append('}');
        } else if (o instanceof Collection<?> c) {
            if (c.isEmpty()) { b.append("[]"); return; }
            b.append("[\n"); int i = 0;
            for (Object v : c) { b.append(in).append("  "); write(v, b, in + "  "); b.append(++i < c.size() ? ",\n" : "\n"); }
            b.append(in).append(']');
        } else if (o == null || o instanceof Number || o instanceof Boolean) b.append(o); else str(o.toString(), b);
    }
    private static void str(String s, StringBuilder b) {
        b.append('"');
        for (char c : s.toCharArray()) switch (c) {
            case '"' -> b.append("\\\""); case '\\' -> b.append("\\\\"); case '\n' -> b.append("\\n"); case '\t' -> b.append("\\t"); case '\r' -> b.append("\\r");
            default -> { if (c < 32) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
        }
        b.append('"');
    }

    // Strict: capability files are written by an assistant, so a cut-off or malformed file must be an error with a position
    private final String s; private int i;
    private Json(String s) { this.s = s; }
    static Object read(String s) {
        Json j = new Json(s.startsWith("\uFEFF") ? s.substring(1) : s); Object o = j.value(0);
        j.space(); if (j.i < j.s.length()) throw j.error("unexpected text after the end");
        return o;
    }
    private IllegalArgumentException error(String m) {
        String before = s.substring(0, Math.min(i, s.length()));
        return new IllegalArgumentException(m + " at line " + (before.chars().filter(c -> c == '\n').count() + 1) + ", column " + (before.length() - before.lastIndexOf('\n')));
    }
    private void space() { while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) i++; }
    private char next() { space(); if (i >= s.length()) throw error("the file ends too early"); return s.charAt(i); }
    private void expect(char c) { if (next() != c) throw error("expected " + c); i++; }
    private Object value(int depth) {
        if (depth > 200) throw error("nested too deeply");
        char c = next();
        if (c == '{') {
            Map<String, Object> m = new LinkedHashMap<>(); i++; if (next() == '}') { i++; return m; }
            do { if (next() != '"') throw error("expected a key in quotes"); String k = string(); expect(':'); Object v = value(depth + 1);
                if (m.containsKey(k)) throw error("the key \"" + k + "\" is used twice"); m.put(k, v); } while (more('}'));
            return m;
        }
        if (c == '[') { List<Object> l = new ArrayList<>(); i++; if (next() == ']') { i++; return l; } do l.add(value(depth + 1)); while (more(']')); return l; }
        if (c == '"') return string();
        int a = i; while (i < s.length() && ",]}: \n\r\t\"".indexOf(s.charAt(i)) < 0) i++;
        String w = s.substring(a, i);
        switch (w) { case "null": return null; case "true": return true; case "false": return false; default: }
        if (w.matches("-?(0|[1-9]\\d{0,17})")) return Long.valueOf(w);
        if (w.matches("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?")) return Double.valueOf(w);
        i = a; throw error("expected a value");
    }
    private boolean more(char end) { char c = next(); if (c != ',' && c != end) throw error("expected , or " + end); i++; return c == ','; }
    private String string() {
        StringBuilder b = new StringBuilder(); i++;
        while (true) {
            if (i >= s.length()) throw error("the file ends inside a string");
            char c = s.charAt(i++);
            if (c == '"') return b.toString();
            if (c < 32) { i--; throw error("line breaks and tabs inside a string must be written as \\n and \\t"); }
            if (c != '\\') { b.append(c); continue; }
            c = i < s.length() ? s.charAt(i++) : ' ';
            switch (c) { case 'n' -> b.append('\n'); case 't' -> b.append('\t'); case 'r' -> b.append('\r'); case 'b' -> b.append('\b'); case 'f' -> b.append('\f');
                case '"', '\\', '/' -> b.append(c);
                case 'u' -> { if (i + 4 > s.length() || !s.substring(i, i + 4).matches("[0-9a-fA-F]{4}")) throw error("bad \\u escape"); b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                default -> throw error("bad escape \\" + c); }
        }
    }
}
