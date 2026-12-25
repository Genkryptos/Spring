package capmap;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.*;

/**
 * Says what changed since a person last accepted the capabilities, so that only that needs work. The baseline is a small file
 * next to the capabilities, kept in Git: ids and hashes, no source. It therefore works in a fresh clone, where there is no older index.
 */
final class Delta {
    static final String FILE = "capmap-baseline.tsv";
    private static final int MANY = 20;          // a change that runs in more flows than this is reported once, not for each flow
    private record Flow(String kind, String trigger, String shape) {}
    private final Connection db; private final Path file, folder;
    private final Map<String, Flow> flows = new TreeMap<>(); private final Map<String, Set<String>> steps = new HashMap<>();
    private final Map<String, String> code = new TreeMap<>(); private String rules = "", missing = "0";

    Delta(Connection db, Path folder) throws Exception {
        this.db = db; this.folder = folder; file = folder.resolve(FILE);
        Map<String, Set<String>> shape = new HashMap<>();
        rows("select flow_id,method_id,hash from flow_step join code_index on id=method_id union select flow_id,field_id,hash from flow_field join code_index on id=field_id", r -> {
            steps.computeIfAbsent(r.getString(1), k -> new TreeSet<>()).add(r.getString(2)); code.put(r.getString(2), r.getString(3)); });
        rows("select flow_id,kind,op,target from flow_exit", r -> shape.computeIfAbsent(r.getString(1), k -> new TreeSet<>()).add(r.getString(2) + " " + r.getString(3) + " " + r.getString(4)));
        rows("select id,kind,trigger from flow", r -> flows.put(r.getString(1), new Flow(r.getString(2), clean(r.getString(3)),
                Extractor.sha(steps.getOrDefault(r.getString(1), Set.of()) + "|" + shape.getOrDefault(r.getString(1), Set.of())))));
        for (String x : Store.info(db, "rules")) rules = x;
        for (String w : Store.info(db, "warning")) if (w.matches("\\d+ library packages.*")) missing = w.substring(0, w.indexOf(' '));
    }
    private interface Row { void read(ResultSet r) throws SQLException; }
    private void rows(String sql, Row row) throws SQLException { try (Statement s = db.createStatement(); ResultSet r = s.executeQuery(sql)) { while (r.next()) row.read(r); } }
    private static String clean(String s) { return s.replaceAll("\\s+", " "); }

    /** Records the code as it is now. Refused while a capability is out of date, because that would hide it. */
    String accept() throws Exception {
        String problems = load();
        if (!problems.isEmpty()) throw new IllegalArgumentException("The baseline was not changed. Fix these first:\n" + problems);
        StringBuilder b = new StringBuilder("# capmap baseline: what the code looked like when these capabilities were accepted. Written by capmap; do not edit.\n");
        b.append("INFO\t").append(rules).append('\t').append(missing).append('\n');
        flows.forEach((id, f) -> b.append("FLOW\t").append(id).append('\t').append(f.kind).append('\t').append(f.shape).append('\t').append(f.trigger).append('\n'));
        code.forEach((id, h) -> b.append("CODE\t").append(id).append('\t').append(h).append('\n'));
        Files.writeString(file, b);
        return "Wrote " + file + " (" + flows.size() + " flows, " + covered().size() + " of them described). Commit it together with the capabilities.";
    }
    /** Loads the capability files. Returns only the lines about files that are not fine. */
    private String load() throws Exception {
        try (Stream<Path> s = Files.list(folder)) { if (s.noneMatch(f -> f.toString().endsWith(".json"))) return ""; }
        var out = new ByteArrayOutputStream(); new Capabilities(db).save(folder, new PrintStream(out, true, StandardCharsets.UTF_8));
        return out.toString(StandardCharsets.UTF_8).lines().filter(l -> l.matches("(STALE|REJECTED|  - ).*")).map(l -> "  " + l + "\n").collect(Collectors.joining());
    }
    private Map<String, Set<String>> covered() throws SQLException {
        Map<String, Set<String>> by = new TreeMap<>(); rows("select flow_id,capability_id from capability_flow", r -> by.computeIfAbsent(r.getString(1), k -> new TreeSet<>()).add(r.getString(2))); return by;
    }

    String report() throws Exception {
        String problems = load(); var covered = covered(); StringBuilder b = new StringBuilder();
        if (!Files.exists(file)) return "No baseline in " + folder + ", so there is nothing to compare with. " + flows.size() + " flows, " + covered.size() + " of them described.\n" + problems
                + "When the capabilities are right, run: capmap baseline " + folder + "\n";
        Map<String, Flow> old = new TreeMap<>(); Map<String, String> oldCode = new HashMap<>(); String oldRules = "", oldMissing = "0";
        for (String l : Files.readAllLines(file)) {
            String[] c = l.split("\t", -1);
            if (c[0].equals("FLOW") && c.length == 5) old.put(c[1], new Flow(c[2], c[4], c[3]));
            else if (c[0].equals("CODE") && c.length == 3) oldCode.put(c[1], c[2]);
            else if (c[0].equals("INFO") && c.length == 3) { oldRules = c[1]; oldMissing = c[2]; }
            else if (!l.isBlank() && !l.startsWith("#")) throw new IllegalArgumentException(file + " is damaged at: " + Extractor.oneLine(l, 80) + "\nRestore it from Git.");
        }
        if (!oldRules.equals(rules)) b.append("WARNING: the baseline was made with other capmap rules, so some changes below may not come from the code.\n");
        if (!oldMissing.equals(missing)) b.append("WARNING: ").append(missing).append(" library packages are missing now, ").append(oldMissing).append(" when the baseline was made, so some changes below may not come from the code. Collect the libraries again.\n");

        List<String> added = new ArrayList<>(), other = new ArrayList<>(), gone = new ArrayList<>(); Map<String, Set<String>> why = new TreeMap<>(), check = new TreeMap<>();
        flows.forEach((id, f) -> {
            if (!old.containsKey(id)) { added.add(line(id, f)); return; }
            Set<String> parts = new TreeSet<>();
            for (String s : steps.getOrDefault(id, Set.of())) { String h = oldCode.get(s); if (h == null) parts.add("new " + s); else if (!h.equals(code.get(s))) parts.add("changed " + s); }
            if (parts.isEmpty() && !old.get(id).shape.equals(f.shape)) parts.add("it no longer runs or reaches everything it did");
            if (!parts.isEmpty()) why.put(id, parts);
        });
        old.forEach((id, f) -> { if (!flows.containsKey(id)) gone.add(line(id, f)); });
        Set<String> stale = new TreeSet<>(); rows("select id from capability where status='STALE'", r -> stale.add(r.getString(1)));
        Map<String, Set<String>> runs = new TreeMap<>(); why.forEach((id, parts) -> { for (String x : parts) if (x.contains("#")) runs.computeIfAbsent(x, k -> new TreeSet<>()).add(id); });
        runs.values().removeIf(ids -> ids.size() <= MANY);
        Set<String> quoted = new TreeSet<>(); rows("select capability_id,code_id from capability_code where status='STALE'", r -> quoted.add(r.getString(1) + " changed " + r.getString(2)));
        Map<String, Map<String, Set<String>>> redo = new TreeMap<>();
        why.forEach((id, parts) -> { for (String c : covered.getOrDefault(id, Set.of())) if (stale.contains(c)) for (String x : parts) if (!runs.containsKey(x) || quoted.contains(c + " " + x)) redo.computeIfAbsent(c, k -> new TreeMap<>()).computeIfAbsent(x, k -> new TreeSet<>()).add(id); });
        StringBuilder bad = new StringBuilder(); boolean skip = false;          // the changed methods say more than one line for every quote; anything else is shown as save says it
        for (String l : problems.lines().toList()) {
            if (!l.startsWith("    - ")) { String c = l.replaceAll("^  STALE +(\\S+).*", "$1"); skip = redo.containsKey(c); if (skip) { bad.append("  ").append(c).append('\n'); list(bad, "    ", redo.get(c).entrySet().stream().map(e -> e.getKey() + "  (flow " + String.join(", ", e.getValue()) + ")").toList(), 30); } }
            if (!skip) bad.append(l).append('\n');
        }
        int changed = why.size();
        why.values().forEach(parts -> parts.removeAll(runs.keySet())); int only = (int) why.values().stream().filter(Set::isEmpty).count(); why.values().removeIf(Set::isEmpty);
        why.forEach((id, parts) -> {
            Set<String> caps = new TreeSet<>(covered.getOrDefault(id, Set.of()));
            if (caps.isEmpty()) other.add(line(id, flows.get(id)));
            caps.removeAll(stale); for (String c : caps) check.computeIfAbsent(c, k -> new TreeSet<>()).add(id);
        });
        if (added.isEmpty() && gone.isEmpty() && changed == 0 && problems.isEmpty()) return b + "Nothing changed since the baseline. " + flows.size() + " flows, " + covered.size() + " of them described.\n";

        b.append(flows.size()).append(" flows: ").append(added.size()).append(" new, ").append(changed).append(" changed").append(only == 0 ? "" : " (" + only + " of them only in shared code)").append(", ").append(gone.size()).append(" gone, ").append(flows.size() - added.size() - changed).append(" the same.\n");
        if (!problems.isEmpty()) b.append("\nREDO: the quoted code changed or is gone\n").append(bad);
        if (!check.isEmpty()) b.append("\nCHECK: every quote still holds, but other code in the flow changed\n");
        check.forEach((c, ids) -> { b.append("  ").append(c).append('\n'); for (String id : ids) { b.append("    ").append(line(id, flows.get(id))).append('\n'); list(b, "      ", why.get(id), 12); } });
        if (!runs.isEmpty()) {
            b.append("\nSHARED: changed code that runs in more than ").append(MANY).append(" flows, so it is listed only here\n");
            list(b, "  ", runs.entrySet().stream().sorted(Comparator.comparingInt(e -> -e.getValue().size())).map(e -> {
                Set<String> caps = new TreeSet<>(); for (String id : e.getValue()) caps.addAll(covered.getOrDefault(id, Set.of()));
                return e.getKey() + "  (" + e.getValue().size() + " flows" + (caps.isEmpty() ? "" : "; capabilities: " + caps.stream().limit(10).collect(Collectors.joining(", ")) + (caps.size() > 10 ? " and " + (caps.size() - 10) + " more" : "")) + ")"; }).toList(), 40);
        }
        section(b, "NEW: flows that no capability describes yet", added); section(b, "GONE: flows that no longer exist", gone);
        section(b, "CHANGED, but not described by any capability: nothing to do", other);
        return b.toString();
    }
    private static String line(String id, Flow f) { return id + "  " + f.kind + "  " + f.trigger; }
    private static void section(StringBuilder b, String title, List<String> l) { if (!l.isEmpty()) { b.append('\n').append(title).append('\n'); list(b, "  ", l, title.startsWith("CHANGED") ? 5 : 100); } }
    private static void list(StringBuilder b, String indent, Collection<String> l, int max) {
        l.stream().limit(max).forEach(x -> b.append(indent).append(x).append('\n')); if (l.size() > max) b.append(indent).append("... and ").append(l.size() - max).append(" more\n");
    }
}
