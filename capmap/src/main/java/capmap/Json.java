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

    private final String s; private int i;
    private Json(String s) { this.s = s; }
    static Object read(String s) { return new Json(s).value(); }
    private char next() { while (Character.isWhitespace(s.charAt(i))) i++; return s.charAt(i); }
    private Object value() {
        char c = next();
        if (c == '{') { Map<String, Object> m = new LinkedHashMap<>(); i++; if (next() == '}') { i++; return m; }
            do { next(); String k = string(); next(); i++; m.put(k, value()); } while (sep()); return m; }
        if (c == '[') { List<Object> l = new ArrayList<>(); i++; if (next() == ']') { i++; return l; } do l.add(value()); while (sep()); return l; }
        if (c == '"') return string();
        int a = i; while (i < s.length() && ",]} \n\r\t".indexOf(s.charAt(i)) < 0) i++;
        String w = s.substring(a, i); return w.equals("null") ? null : w;
    }
    private boolean sep() { char c = next(); i++; return c == ','; }
    private String string() {
        StringBuilder b = new StringBuilder(); i++;
        for (char c; (c = s.charAt(i++)) != '"'; ) {
            if (c != '\\') { b.append(c); continue; }
            c = s.charAt(i++);
            switch (c) { case 'n' -> b.append('\n'); case 't' -> b.append('\t'); case 'r' -> b.append('\r'); case 'b' -> b.append('\b'); case 'f' -> b.append('\f');
                case 'u' -> { b.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; } default -> b.append(c); }
        }
        return b.toString();
    }
}
