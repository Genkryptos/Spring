package capmap;

import capmap.Model.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.*;

/** SQLite persistence. The code tables are rebuilt on every index run; capabilities stay and are checked again. */
final class Store implements AutoCloseable {
    private static final int VERSION = 4;       // 2: masked source, evidence. 3: index_info. 4: flow_cut. Raise it when a table changes
    final Connection db; final boolean outdated; private final int version;
    Store(Path file) throws Exception {
        if (file.toAbsolutePath().getParent() != null) Files.createDirectories(file.toAbsolutePath().getParent());
        db = DriverManager.getConnection("jdbc:sqlite:" + file);
        boolean isNew;
        try (Statement s = db.createStatement()) {
            try (ResultSet r = s.executeQuery("select count(*) from sqlite_master")) { isNew = r.getInt(1) == 0; }
            try (ResultSet r = s.executeQuery("pragma user_version")) { version = r.getInt(1); outdated = !isNew && version < VERSION; }
            if (isNew) s.execute("pragma user_version=" + VERSION);
        }
        if (isNew) create();
    }
    private void create() throws SQLException {
        try (Statement s = db.createStatement()) {
            for (String q : """
                create table if not exists code_index(id text primary key, kind text, name text, type text, file text, line_start int, line_end int, hash text, annotations text, reached text, flow_count int, source text);
                create table if not exists code_edge(from_id text, to_id text, type text, confidence text, reason text, line int);
                create table if not exists signal(method_id text, kind text, text text, line int);
                create table if not exists flow(id text primary key, kind text, trigger text, entry_id text, confidence text);
                create table if not exists flow_step(flow_id text, method_id text, depth int, confidence text, via text);
                create table if not exists flow_cut(flow_id text, method text, primary key(flow_id, method)) without rowid;
                create table if not exists flow_exit(flow_id text, kind text, op text, target text, method_id text, line int, confidence text);
                create table if not exists index_info(key text, value text);
                create table if not exists flow_field(flow_id text, field_id text);
                create table if not exists flow_link(from_flow text, to_flow text);
                create table if not exists capability(id text primary key, name text, description text, actor text, trigger_type text, rules_json text, effects_json text, status text);
                create table if not exists capability_flow(capability_id text, flow_id text);
                create table if not exists capability_code(capability_id text, item text, code_id text, line int, quote text, hash text, status text, reason text);
                create index if not exists edge_from on code_edge(from_id);
                create index if not exists edge_to on code_edge(to_id);
                create index if not exists step_flow on flow_step(flow_id);
                create virtual table if not exists code_fts using fts5(id unindexed, words)""".split(";\\s*\\n")) s.execute(q);
        }
    }
    private void batch(String sql, List<Object[]> rows) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement(sql)) {
            for (Object[] r : rows) { for (int i = 0; i < r.length; i++) ps.setObject(i + 1, r[i]); ps.addBatch(); }
            ps.executeBatch();
        }
    }
    /** Returns added, changed and removed method ids compared with the previous run. */
    Map<String, List<String>> save(Project p, FlowBuilder fb, String rules) throws SQLException {
        Map<String, String> old = new HashMap<>();
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("select id,hash from code_index where kind='METHOD'")) { while (r.next()) old.put(r.getString(1), r.getString(2)); }
        db.setAutoCommit(false);
        if (version < 2) try (Statement s = db.createStatement()) { for (String t : List.of("capability", "capability_code")) s.execute("drop table if exists " + t); }   // never used before version 2
        try (Statement s = db.createStatement()) { for (String t : List.of("index_info", "flow_field", "code_index", "code_edge", "signal", "flow", "flow_step", "flow_cut", "flow_exit", "flow_link", "code_fts")) s.execute("drop table if exists " + t); }
        create();                                             // drop, not delete: an older index may have other columns
        List<Object[]> code = new ArrayList<>(), sig = new ArrayList<>(), fts = new ArrayList<>(), edges = new ArrayList<>(), flows = new ArrayList<>(), steps = new ArrayList<>(), exits = new ArrayList<>(), fields = new ArrayList<>(), links = new ArrayList<>();
        for (Type t : p.types.values()) {
            code.add(new Object[]{t.id, t.kind, t.simple, null, t.file, t.start, t.end, t.hash, names(t.anns), null, null, null});
            for (Signal s : t.constraints) sig.add(new Object[]{t.id, s.kind(), s.text(), s.line()});
        }
        for (Field d : p.fields.values()) code.add(new Object[]{d.id(), "FIELD", d.name(), d.type(), d.file(), d.start(), d.end(), d.hash(), null, null, null, d.source()});
        Map<String, List<String>> diff = new TreeMap<>(Map.of("added", new ArrayList<>(), "changed", new ArrayList<>(), "removed", new ArrayList<>()));
        for (Method m : p.methods.values()) {
            int n = fb.usedBy.getOrDefault(m.id, Set.of()).size();
            code.add(new Object[]{m.id, "METHOD", m.name, m.type, m.file, m.start, m.end, m.hash, names(m.anns), n > 0 ? "FLOW" : fb.unreachedReason(m), n, m.source});
            for (Signal s : m.signals) sig.add(new Object[]{m.id, s.kind(), s.text(), s.line()});
            if (!p.types.get(m.type).generated) fts.add(new Object[]{m.id, words(m.label() + " " + m.signals.stream().map(Signal::text).collect(Collectors.joining(" ")) + " " + m.source)});
            String h = old.remove(m.id); if (h == null) diff.get("added").add(m.id); else if (!h.equals(m.hash)) diff.get("changed").add(m.id);
        }
        diff.get("removed").addAll(old.keySet());
        List<Object[]> cuts = new ArrayList<>(); Map<String, String> short_ = new HashMap<>();              // hashes, because there can be very many
        for (Edge e : fb.edges) edges.add(new Object[]{e.from(), e.to(), e.type(), e.sure().name(), e.why(), e.line()});
        for (var i : p.impls.entrySet()) for (Impl m : i.getValue()) if (!m.method().equals(i.getKey())) edges.add(new Object[]{m.method(), i.getKey(), "IMPLEMENTS", "CERTAIN", m.type(), 0});
        for (Flow f : fb.flows) {
            flows.add(new Object[]{f.id, f.kind, f.trigger, f.entry, f.sure.name()});
            for (Step s : f.steps) steps.add(new Object[]{f.id, s.method(), s.depth(), s.sure().name(), s.via()});
            for (String c : f.cut) cuts.add(new Object[]{f.id, short_.computeIfAbsent(c, Extractor::sha)});
            for (Exit x : f.exits) exits.add(new Object[]{f.id, x.kind(), x.op(), x.target(), x.method(), x.line(), x.sure().name()});
            Set<String> checked = new TreeSet<>();
            for (Step s : f.steps) for (String v : p.methods.get(s.method()).validParams) for (Type t : Report.withParents(p, v)) for (Signal g : t.constraints) checked.add(t.id + "#" + g.text().split(" ")[0]);
            for (String d : checked) fields.add(new Object[]{f.id, d});
            for (String t : f.triggers) links.add(new Object[]{f.id, t});
        }
        batch("insert or ignore into flow_cut values(?,?)", cuts);
        batch("insert into code_index values(?,?,?,?,?,?,?,?,?,?,?,?)", code); batch("insert into signal values(?,?,?,?)", sig); batch("insert into code_fts values(?,?)", fts);
        batch("insert into code_edge values(?,?,?,?,?,?)", edges); batch("insert into flow values(?,?,?,?,?)", flows); batch("insert into flow_step values(?,?,?,?,?)", steps);
        batch("insert into flow_exit values(?,?,?,?,?,?,?)", exits); batch("insert into flow_field values(?,?)", fields); List<Object[]> info = new ArrayList<>(); for (String w : p.warnings) info.add(new Object[]{"warning", w});
        info.add(new Object[]{"fingerprint", Extractor.sha(Stream.concat(p.methods.values().stream().map(m -> m.id + m.hash), Stream.concat(p.fields.values().stream().map(d -> d.id() + d.hash()), fb.flows.stream().map(f -> f.id + f.sure))).collect(Collectors.joining("\n")))});
        info.add(new Object[]{"rules", rules}); info.add(new Object[]{"repo", p.repo.toString()}); for (String x : p.secretParameters) info.add(new Object[]{"secret parameter", x});
        batch("insert into index_info values(?,?)", info); batch("insert into flow_link values(?,?)", links);
        db.commit(); db.setAutoCommit(true);
        try (Statement s = db.createStatement()) { s.execute("pragma user_version=" + VERSION); s.execute("vacuum"); }   // vacuum: freed pages would keep source from before masking, or from older secret rules
        return diff;
    }
    /** The index and its files are complete for these inputs. */
    void done(String inputs) throws SQLException { List<Object[]> l = new ArrayList<>(); l.add(new Object[]{"inputs", inputs}); batch("insert into index_info values(?,?)", l); }
    static List<String> info(Connection db, String key) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement q = db.prepareStatement("select value from index_info where key=?")) { q.setString(1, key); try (ResultSet r = q.executeQuery()) { while (r.next()) out.add(r.getString(1)); } }
        return out;
    }
    private static String names(List<Ann> a) { return a.stream().map(Ann::name).collect(Collectors.joining(",")); }
    /** Splits camelCase so "transfer limit" finds transferLimitExceeded. */
    static String words(String s) { return s + " " + s.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replaceAll("[^A-Za-z0-9]+", " "); }

    List<String> search(String text) throws SQLException {
        String q = Arrays.stream(text.split("[^A-Za-z0-9]+")).filter(w -> !w.isBlank()).map(w -> "\"" + w + "\"*").collect(Collectors.joining(" OR "));
        List<String> out = new ArrayList<>();
        if (q.isEmpty()) return out;
        try (PreparedStatement ps = db.prepareStatement("""
                select c.id, c.file, c.line_start, c.reached, (select group_concat(f.id || ' ' || f.trigger, '; ') from flow_step s join flow f on f.id=s.flow_id where s.method_id=c.id)
                from code_fts join code_index c on c.id=code_fts.id where code_fts match ? and not (c.reached='DECLARATION' and exists(select 1 from code_edge e where e.to_id=c.id and e.type='IMPLEMENTS')) order by bm25(code_fts) limit 10""")) {
            ps.setString(1, q);
            try (ResultSet r = ps.executeQuery()) { while (r.next()) out.add(r.getString(1).replaceAll("^.*\\.(?=[^.]*#)", "") + "\n    " + r.getString(2) + ":" + r.getInt(3)
                    + "\n    flows: " + (r.getString(5) == null ? "none (" + r.getString(4) + ")" : r.getString(5))); }
        }
        return out;
    }
    @Override public void close() throws SQLException { db.close(); }
}
