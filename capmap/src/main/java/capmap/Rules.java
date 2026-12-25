package capmap;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Framework knowledge, loaded from a .properties file so a new framework is mostly configuration. */
final class Rules {
    private final Properties p = new Properties();

    static Rules load(Path custom) throws IOException {
        Rules r = new Rules();
        try (InputStream in = custom != null ? Files.newInputStream(custom)
                : Rules.class.getResourceAsStream("/spring.properties")) { r.p.load(in); }
        // An older or partial rules file must not switch secret masking off without anyone noticing
        Properties standard = new Properties();
        try (InputStream in = Rules.class.getResourceAsStream("/spring.properties")) { standard.load(in); }
        for (String k : standard.stringPropertyNames()) if (k.startsWith("secret.")) r.p.putIfAbsent(k, standard.getProperty(k));
        return r;
    }
    /** Changes when any rule does. */
    String fingerprint() { return Extractor.sha(new TreeMap<>(p).toString()); }
    int number(String key, int standard) { return Integer.parseInt(p.getProperty(key, "" + standard).trim()); }
    Set<String> set(String key) {
        Set<String> s = new LinkedHashSet<>();
        for (String v : p.getProperty(key, "").split(",")) if (!v.isBlank()) s.add(v.trim());
        return s;
    }
    List<String> startingWith(String prefix) {
        return p.stringPropertyNames().stream().filter(k -> k.startsWith(prefix)).sorted().map(p::getProperty).filter(v -> !v.isBlank()).toList();
    }
    boolean matchesCall(String key, String type, String method) {
        for (String rule : set(key)) {
            int dot = rule.lastIndexOf('.');
            String t = rule.substring(0, dot), m = rule.substring(dot + 1);
            if (t.equals(type) && (m.endsWith("*") ? method.startsWith(m.substring(0, m.length() - 1)) : m.equals(method)))
                return true;
        }
        return false;
    }
    boolean isWrite(String method) {
        for (String w : set("db.write")) if (method.startsWith(w)) return true;
        return false;
    }
}
