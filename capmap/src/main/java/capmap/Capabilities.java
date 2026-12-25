package capmap;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.*;

/**
 * Checks capability files against the index and loads them. The files are the source of truth; the database holds a copy.
 * Evidence that is wrong is rejected. Evidence whose code has changed since is loaded as STALE and is not proof.
 */
final class Capabilities {
    /** code = the indexed method or field. In a story it may be null; then the quote is from file, and hash is null until capmap has recorded it. */
    record Evidence(String item, String code, String file, int line, String quote, String hash) {}
    private record Capability(String id, String name, String description, String actor, List<String> flows, List<?> rules, List<?> effects, List<Evidence> evidence) {}
    /** line = where the quote is now. reason = null when the evidence still holds. */
    record Check(boolean changed, String reason, int line) {}
    static final class Invalid extends Exception { final List<String> problems; Invalid(List<String> p) { problems = p; } }

    private final Connection db;
    Capabilities(Connection db) { this.db = db; }

    /** Saves one file, or a whole folder. A folder replaces what is loaded, so deleted files disappear. Returns false if any file was rejected. */
    boolean save(Path path, java.io.PrintStream out) throws Exception {
        boolean folder = Files.isDirectory(path); List<Path> files;
        if (folder) try (Stream<Path> s = Files.list(path)) { files = s.filter(f -> f.toString().endsWith(".json")).sorted().toList(); }
        else files = List.of(path);
        if (files.isEmpty()) throw new IllegalArgumentException("No .json files in " + path);
        int rejected = 0, stale = 0; Set<String> ids = new HashSet<>();
        for (Path f : files) {
            try {
                Capability c = parse(f); Map<Evidence, Check> checks = check(c);
                ids.add(c.id); store(c, checks);
                List<String> old = checks.entrySet().stream().filter(e -> e.getValue().reason != null).map(e -> e.getKey().item + ": " + e.getValue().reason).toList();
                if (!old.isEmpty()) stale++;
                out.printf("%-9s %s  (%d rules, %d effects, %d flows)%n", old.isEmpty() ? "OK" : "STALE", c.id, c.rules.size(), c.effects.size(), c.flows.size());
                old.forEach(x -> out.println("  - " + x));
            } catch (Invalid e) {
                rejected++; out.println("REJECTED  " + f + "  (not loaded)"); e.problems.forEach(x -> out.println("  - " + x));
            }
        }
        if (folder && rejected == 0) for (String id : loaded()) if (!ids.contains(id)) { delete(id); out.println("REMOVED   " + id + "  (no file in " + path + ")"); }
        out.printf("%n%d loaded, %d of them STALE, %d rejected%n", files.size() - rejected, stale, rejected);
        return rejected == 0;
    }

    /** After a new index: compares every loaded capability with the code as it is now. Returns one line per problem. */
    List<String> recheck() throws SQLException {
        List<String> out = new ArrayList<>();
        for (String id : loaded()) {
            List<String> flows = column("select flow_id from capability_flow where capability_id=? order by flow_id", id);
            List<Evidence> evidence = new ArrayList<>();
            try (PreparedStatement q = db.prepareStatement("select item,code_id,line,quote,hash from capability_code where capability_id=?")) {
                q.setString(1, id);
                try (ResultSet r = q.executeQuery()) { while (r.next()) evidence.add(new Evidence(r.getString(1), r.getString(2), null, r.getInt(3), r.getString(4), r.getString(5))); }
            }
            boolean stale = false;
            for (String f : flows) if (!flowExists(f)) { stale = true; out.add(id + ": flow " + f + " no longer exists"); }
            for (Evidence e : evidence) {
                Check c = check(e, flows);
                if (c.reason != null) { stale = true; out.add(id + ": " + e.item + ": " + c.reason); }
                run("update capability_code set status=?, reason=?, line=? where capability_id=? and item=? and code_id=? and quote=?", c.reason == null ? "OK" : "STALE", c.reason, c.line, id, e.item, e.code, e.quote);
            }
            run("update capability set status=? where id=?", stale ? "STALE" : "OK", id);
        }
        return out;
    }

    // ---- reading a file ----
    private static final Set<String> KEYS = Set.of("id", "name", "description", "actor", "flows", "rules", "effects");
    private Capability parse(Path f) throws Exception {
        Object o;
        try { o = Json.read(Files.readString(f)); }
        catch (IllegalArgumentException e) { throw new Invalid(List.of("not valid JSON: " + e.getMessage())); }
        catch (java.nio.charset.CharacterCodingException e) { throw new Invalid(List.of("not UTF-8 text")); }
        if (!(o instanceof Map<?, ?> m)) throw new Invalid(List.of("must be one JSON object"));
        List<String> bad = new ArrayList<>();
        for (Object k : m.keySet()) if (!KEYS.contains(k)) bad.add("unknown key \"" + k + "\"; use " + new TreeSet<>(KEYS));
        String id = text(m, "id", "", bad), name = text(m, "name", "", bad), description = text(m, "description", "", bad), actor = text(m, "actor", "", bad);
        if (id != null && !id.matches("[a-z0-9]+(-[a-z0-9]+)*")) bad.add("id must be lower-case words joined by hyphens, such as place-order");
        else if (id != null && !f.getFileName().toString().equals(id + ".json")) bad.add("the file must be called " + id + ".json, like its id");
        List<String> flows = new ArrayList<>();
        for (Object x : list(m, "flows", "", bad)) if (x instanceof String s && s.matches("[0-9a-f]{10}")) { if (!flows.contains(s)) flows.add(s); } else bad.add("flows: " + x + " is not a full flow id");
        if (flows.isEmpty()) bad.add("flows must name at least one flow id");
        List<Evidence> evidence = new ArrayList<>();
        List<?> rules = list(m, "rules", "", bad), effects = list(m, "effects", "", bad);
        items("rules", rules, evidence, bad); items("effects", effects, evidence, bad);
        if (evidence.isEmpty()) bad.add("there is no evidence: add at least one rule or effect with a quote");
        if (!bad.isEmpty()) throw new Invalid(bad);
        return new Capability(id, name, description, actor, flows, rules, effects, evidence);
    }
    private static void items(String key, List<?> items, List<Evidence> out, List<String> bad) {
        for (int i = 0; i < items.size(); i++) {
            String at = key + "[" + i + "]";
            if (!(items.get(i) instanceof Map<?, ?> m)) { bad.add(at + " must be an object with text and evidence"); continue; }
            for (Object k : m.keySet()) if (!Set.of("text", "evidence").contains(k)) bad.add(at + ": unknown key \"" + k + "\"");
            text(m, "text", at + ".", bad);
            List<?> l = list(m, "evidence", at + ".", bad);
            if (l.isEmpty()) bad.add(at + " has no evidence");
            evidence(at, l, out, bad, false);
        }
    }
    /** anyFile: evidence may name a file instead of a method, and may leave the hash for capmap to record. */
    static void evidence(String at, List<?> l, List<Evidence> out, List<String> bad, boolean anyFile) {
        for (int j = 0; j < l.size(); j++) {
            String e = at + ".evidence[" + j + "]";
            if (!(l.get(j) instanceof Map<?, ?> v)) { bad.add(e + " must be an object with " + (anyFile ? "file and quote" : "code, quote and hash")); continue; }
            for (Object k : v.keySet()) if (!Set.of("code", "file", "line", "quote", "hash").contains(k)) bad.add(e + ": unknown key \"" + k + "\"");
            boolean byFile = anyFile && v.get("code") == null;
            String file = byFile ? text(v, "file", e + ".", bad) : null, code = byFile ? null : text(v, "code", e + ".", bad), quote = text(v, "quote", e + ".", bad), hash = anyFile && v.get("hash") == null ? null : text(v, "hash", e + ".", bad);
            int line = v.get("line") instanceof Long n && n > 0 && n < Integer.MAX_VALUE ? n.intValue() : 0;
            if (line == 0 && v.containsKey("line")) bad.add(e + ".line must be a line number, or left out");
            if (quote != null && quote.contains(Secrets.MASK)) bad.add(e + ": the quote contains a masked secret; quote a part of the code without it");
            else if (quote != null && !longEnough(quote)) bad.add(e + ": the quote is too short to prove anything");
            if ((code != null || file != null) && quote != null && !quote.contains(Secrets.MASK) && longEnough(quote) && (anyFile || hash != null)) out.add(new Evidence(e, code, file, line, quote, hash));
        }
    }
    static String text(Map<?, ?> m, String key, String at, List<String> bad) {
        if (m.get(key) instanceof String s && !s.isBlank()) return s;
        bad.add(at + key + " is missing or is not text"); return null;
    }
    static List<?> list(Map<?, ?> m, String key, String at, List<String> bad) {
        if (m.get(key) instanceof List<?> l) return l;
        bad.add(at + key + " is missing or is not a list"); return List.of();
    }

    // ---- checking against the code ----
    private Map<Evidence, Check> check(Capability c) throws Exception {
        List<String> bad = new ArrayList<>(); Map<Evidence, Check> out = new LinkedHashMap<>();
        for (String f : c.flows) if (!flowExists(f)) bad.add("flow " + f + " is not in the index");
        if (bad.isEmpty()) for (Evidence e : c.evidence) {
            Check k = check(e, c.flows); out.put(e, k);
            if (k.reason != null && !k.changed) bad.add(e.item + ": " + k.reason);
        }
        if (!bad.isEmpty()) throw new Invalid(bad);
        return out;
    }
    /** flows = null if the code need not be in any flow. */
    Check check(Evidence e, List<String> flows) throws SQLException {
        String hash, source; int start;
        try (PreparedStatement q = db.prepareStatement("select hash,source,line_start from code_index where id=? and kind in ('METHOD','FIELD')")) {
            q.setString(1, e.code);
            try (ResultSet r = q.executeQuery()) {
                if (!r.next()) return new Check(false, e.code + " is not in the index (renamed, removed or never existed)", e.line);
                hash = r.getString(1); source = r.getString(2); start = r.getInt(3);
            }
        }
        if (e.hash != null && !e.hash.equals(hash)) return new Check(true, e.code + " has changed (hash was " + e.hash + ", is now " + hash + ")", e.line);
        int line = find(source, start, e.quote, e.line);
        if (line < 0) return new Check(false, "the quote is not inside " + e.code + ": " + Extractor.oneLine(e.quote, 100), e.line);
        if (flows == null) return new Check(false, null, line);
        for (String f : flows) if (!column("select 1 from flow_step where flow_id=?1 and method_id=?2 union all select 1 from flow_field where flow_id=?1 and field_id=?2 limit 1", f, e.code).isEmpty())
            return new Check(false, null, line);
        // the size limit may keep this method in one release and leave it out in the next; it still runs
        for (String f : flows) if (!column("select 1 from flow_cut where flow_id=?1 and method=?2", f, Extractor.sha(e.code)).isEmpty()) return new Check(false, null, line);
        return new Check(false, e.code + " is not part of " + (flows.size() == 1 ? "flow " + flows.get(0) : "any listed flow"), e.line);
    }
    /**
     * Line where the quote starts, or -1. If it occurs more than once, the one nearest the given line. Only spacing may differ,
     * as with the hash: reformatting code does not change what it does.
     */
    static int find(String source, int start, String quote, int near) {
        int best = -1;
        for (int[] p : places(source, quote)) { int line = start - 1 + p[0]; if (best < 0 || Math.abs(line - near) < Math.abs(best - near)) best = line; }
        return best;
    }
    /** First and last line, counted from 1, of every place where the quote occurs. */
    static List<int[]> places(String source, String quote) {
        String p = Arrays.stream(quote.trim().split("\\s+")).map(java.util.regex.Pattern::quote).collect(Collectors.joining("\\s+"));
        var m = java.util.regex.Pattern.compile(p).matcher(source); List<int[]> out = new ArrayList<>(); int line = 1, at = 0;
        while (m.find()) {
            for (; at < m.start(); at++) if (source.charAt(at) == '\n') line++;
            out.add(new int[]{line, line + (int) m.group().chars().filter(c -> c == '\n').count()});
        }
        return out;
    }
    static boolean longEnough(String quote) { return quote.replaceAll("\\s", "").length() >= 8 && quote.matches("(?s).*[A-Za-z]{2}.*"); }

    /** The code on this line, ready to use as a quote: longer if the line is too short, cut to its longest part if it holds a masked secret. */
    static String quote(String source, int start, int line) {
        String[] l = source.split("\n", -1); int i = line - start;
        if (i < 0 || i >= l.length) return null;
        String best = "";
        for (int end = i; end < l.length && !longEnough(best); end++) {
            String[] parts = String.join("\n", Arrays.copyOfRange(l, i, end + 1)).split(java.util.regex.Pattern.quote(Secrets.MASK));
            for (int n = 0; n < parts.length; n++) {
                String part = n == 0 ? parts[n].trim() : parts[n].replaceFirst("^[^\\w@]+", "").trim();
                if (part.length() > best.length()) best = part;
            }
        }
        return longEnough(best) ? best : null;
    }

    // ---- database ----
    private void store(Capability c, Map<Evidence, Check> checks) throws SQLException {
        db.setAutoCommit(false);
        try {
            delete(c.id);
            String kinds = c.flows.stream().map(f -> { try { return column("select kind from flow where id=?", f).get(0); } catch (SQLException e) { throw new IllegalStateException(e); } }).distinct().sorted().collect(Collectors.joining(","));
            run("insert into capability values(?,?,?,?,?,?,?,?)", c.id, c.name, c.description, c.actor, kinds, Json.write(c.rules), Json.write(c.effects),
                    checks.values().stream().anyMatch(k -> k.reason != null) ? "STALE" : "OK");
            for (String f : c.flows) run("insert into capability_flow values(?,?)", c.id, f);
            for (var e : checks.entrySet()) run("insert into capability_code values(?,?,?,?,?,?,?,?)", c.id, e.getKey().item, e.getKey().code, e.getValue().line, e.getKey().quote, e.getKey().hash,
                    e.getValue().reason == null ? "OK" : "STALE", e.getValue().reason);
            db.commit();
        } catch (SQLException | RuntimeException e) { db.rollback(); throw e; }
        finally { db.setAutoCommit(true); }
    }
    private void delete(String id) throws SQLException {
        for (String t : List.of("capability_code", "capability_flow")) run("delete from " + t + " where capability_id=?", id);
        run("delete from capability where id=?", id);
    }
    List<String> loaded() throws SQLException { return column("select id from capability order by id"); }
    boolean flowExists(String id) throws SQLException { return !column("select id from flow where id=?", id).isEmpty(); }
    private void run(String sql, Object... args) throws SQLException {
        try (PreparedStatement q = db.prepareStatement(sql)) { for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]); q.executeUpdate(); }
    }
    private List<String> column(String sql, String... args) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement q = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) q.setString(i + 1, args[i]);
            try (ResultSet r = q.executeQuery()) { while (r.next()) out.add(r.getString(1)); }
        }
        return out;
    }
}
