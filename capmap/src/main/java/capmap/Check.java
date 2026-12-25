package capmap;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.*;

/**
 * Turns a judged story into a report. The AI assistant proposes a verdict for each criterion; this checks that every claim has
 * evidence that still holds, and keeps proposals apart from what a person has confirmed.
 */
final class Check {
    private static final List<String> PROPOSED = List.of("Exists", "Extend", "No evidence found", "Can't tell"), REVIEWED = List.of("Exists", "Extend", "New", "No evidence found", "Can't tell");
    private record Review(String by, String verdict, boolean conflict, String note) {}
    private record Item(String id, String verdict, String reason, String missing, List<String> flows, List<Capabilities.Evidence> evidence, Review review) {
        String settled() { return review != null ? review.verdict : verdict; }
    }
    private final Connection db; private final Capabilities caps; private final List<String> bad = new ArrayList<>();
    Check(Connection db) { this.db = db; caps = new Capabilities(db); }

    static Path matchFile(Path out, String story) { return out.resolve("stories").resolve(story + ".match.json"); }

    /** Returns the Markdown report, or throws with every problem found. */
    String report(Path file, Path out) throws Exception {
        Map<?, ?> m = object(file); keys(m, "", "story", "criteria");
        String story = m.get("story") instanceof String s && Story.slug(s).equals(s) ? s : null;
        if (story == null) throw new Capabilities.Invalid(List.of("story must be the story name from the match file"));
        Path mf = matchFile(out, story);
        if (!Files.exists(mf)) throw new Capabilities.Invalid(List.of("there is no " + mf + "; run capmap match first"));
        Map<?, ?> match = object(mf);
        if (!Objects.equals(match.get("index"), Store.info(db, "fingerprint").get(0))) throw new Capabilities.Invalid(List.of("the code was indexed again after this story was matched; run capmap match again"));

        Map<String, Map<?, ?>> asked = new LinkedHashMap<>(); for (Object o : (List<?>) match.get("criteria")) asked.put((String) ((Map<?, ?>) o).get("id"), (Map<?, ?>) o);
        Map<String, Item> items = new HashMap<>();
        for (Object o : Capabilities.list(m, "criteria", "", bad)) {
            if (!(o instanceof Map<?, ?> c)) { bad.add("criteria must hold objects"); continue; }
            String id = Capabilities.text(c, "id", "criteria: ", bad); if (id == null) continue;
            if (!asked.containsKey(id)) { bad.add(id + " is not in the story"); continue; }
            if (items.containsKey(id)) { bad.add(id + " is judged twice"); continue; }
            items.put(id, item(id, c, asked.get(id)));
        }
        for (String id : asked.keySet()) if (!items.containsKey(id)) bad.add(id + " has no verdict");
        if (!bad.isEmpty()) throw new Capabilities.Invalid(bad);
        Map<Capabilities.Evidence, Capabilities.Check> checked = new HashMap<>();
        for (Item i : items.values()) for (var e : i.evidence) {
            var k = caps.check(e, i.flows); checked.put(e, k);
            if (k.reason() != null && !k.changed()) bad.add(e.item() + ": " + k.reason());
        }
        if (!bad.isEmpty()) throw new Capabilities.Invalid(bad);
        return markdown(match, asked, items, checked);
    }

    private Item item(String id, Map<?, ?> c, Map<?, ?> asked) throws SQLException {
        keys(c, id + ": ", "id", "key", "verdict", "reason", "missing", "flows", "evidence", "review");
        if (!Objects.equals(c.get("key"), asked.get("key"))) bad.add(id + ": key does not match; the wording of this criterion changed after it was judged, or the key was copied wrongly");
        String verdict = Capabilities.text(c, "verdict", id + ": ", bad), reason = Capabilities.text(c, "reason", id + ": ", bad), missing = null;
        if ("New".equals(verdict)) bad.add(id + ": only a person can say New, in review; use \"No evidence found\"");
        else if (verdict != null && !PROPOSED.contains(verdict)) bad.add(id + ": verdict must be one of " + PROPOSED);
        List<String> flows = new ArrayList<>(); List<Capabilities.Evidence> evidence = new ArrayList<>();
        if (c.containsKey("flows")) for (Object f : Capabilities.list(c, "flows", id + ": ", bad)) { if (f instanceof String s && caps.flowExists(s)) flows.add(s); else bad.add(id + ": flow " + f + " is not in the index"); }
        if (c.containsKey("evidence")) Capabilities.evidence(id, Capabilities.list(c, "evidence", id + ": ", bad), evidence, bad);
        if (!evidence.isEmpty() && flows.isEmpty()) bad.add(id + ": evidence needs the flows it belongs to");
        Review review = review(id, c.get("review"));
        for (String v : new LinkedHashSet<>(Arrays.asList(verdict, review == null ? null : review.verdict))) if (("Exists".equals(v) || "Extend".equals(v)) && evidence.isEmpty()) bad.add(id + ": " + v + " needs evidence");
        if (c.get("missing") != null) missing = Capabilities.text(c, "missing", id + ": ", bad);
        if ("Extend".equals(verdict) && c.get("missing") == null) bad.add(id + ": Extend must say what is missing");
        if ("Exists".equals(verdict) && c.get("missing") != null) bad.add(id + ": something is missing, so the verdict is Extend, not Exists");
        if ("No evidence found".equals(verdict)) {
            if (!evidence.isEmpty()) bad.add(id + ": there is evidence, so the verdict cannot be \"No evidence found\"");
            if (((List<?>) asked.get("code_words")).isEmpty()) bad.add(id + ": \"No evidence found\" needs a search with code words; the wording of a story rarely matches the code");
        }
        return new Item(id, verdict, reason, missing, flows, evidence, review);
    }
    private Review review(String id, Object o) {
        if (o == null) return null;
        if (!(o instanceof Map<?, ?> r)) { bad.add(id + ": review must be null or an object"); return null; }
        String at = id + ": review."; keys(r, id + ": review: ", "by", "verdict", "conflict", "note");
        String by = Capabilities.text(r, "by", at, bad), v = Capabilities.text(r, "verdict", at, bad);
        if (v != null && !REVIEWED.contains(v)) bad.add(at + "verdict must be one of " + REVIEWED);
        if (r.get("conflict") != null && !(r.get("conflict") instanceof Boolean)) bad.add(at + "conflict must be true or false");
        String note = r.get("note") == null ? null : Capabilities.text(r, "note", at, bad);
        return new Review(by, v, Boolean.TRUE.equals(r.get("conflict")), note);
    }
    private void keys(Map<?, ?> m, String at, String... allowed) { for (Object k : m.keySet()) if (!List.of(allowed).contains(k)) bad.add(at + "unknown key \"" + k + "\""); }
    private static Map<?, ?> object(Path f) throws Exception {
        try { if (Json.read(Files.readString(f)) instanceof Map<?, ?> m) return m; }
        catch (IllegalArgumentException e) { throw new Capabilities.Invalid(List.of("not valid JSON: " + e.getMessage())); }
        catch (java.nio.charset.CharacterCodingException e) { throw new Capabilities.Invalid(List.of("not UTF-8 text")); }
        throw new Capabilities.Invalid(List.of("must be one JSON object"));
    }

    // ---- the report ----
    private String markdown(Map<?, ?> match, Map<String, Map<?, ?>> asked, Map<String, Item> items, Map<Capabilities.Evidence, Capabilities.Check> checked) throws SQLException {
        Set<String> stale = new HashSet<>(); for (Item i : items.values()) if (i.evidence.stream().anyMatch(e -> checked.get(e).changed())) stale.add(i.id);
        Map<String, Long> count = new LinkedHashMap<>();
        for (String v : List.of("Exists", "Extend", "New", "No evidence found", "Can't tell")) {
            long n = items.values().stream().filter(i -> (stale.contains(i.id) ? "Can't tell" : i.settled()).equals(v)).count(); if (n > 0) count.put(v, n); }
        long confirmed = items.values().stream().filter(i -> i.review != null && !stale.contains(i.id)).count(), conflicts = items.values().stream().filter(i -> i.review != null && i.review.conflict).count();
        StringBuilder b = new StringBuilder("# " + line(match.get("title")) + "\n\n");
        b.append(items.size()).append(items.size() == 1 ? " criterion: " : " criteria: ").append(count.entrySet().stream().map(e -> e.getValue() + " " + e.getKey()).collect(Collectors.joining(", "))).append(".\n\n");
        b.append(confirmed == items.size() ? "**Every verdict is confirmed by a person.**" : "**" + confirmed + " of " + items.size() + " verdicts confirmed by a person.** The others are proposals.");
        if (conflicts > 0) b.append(" **").append(conflicts).append(conflicts == 1 ? " conflicts" : " conflict").append(" with what the code does today.**");
        b.append("\n\n| | Criterion | Verdict | Status |\n|---|---|---|---|\n");
        for (var a : asked.entrySet()) { Item i = items.get(a.getKey());
            b.append("| ").append(i.id).append(" | ").append(line(a.getValue().get("text"))).append(" | **").append(stale.contains(i.id) ? "Can't tell" : i.settled()).append("**").append(i.review != null && i.review.conflict ? ", conflict" : "")
                    .append(" | ").append(stale.contains(i.id) ? "STALE, check again" : i.review != null ? "Confirmed by " + line(i.review.by) : "Proposed").append(" |\n"); }

        for (var a : asked.entrySet()) {
            Item i = items.get(a.getKey()); Map<?, ?> q = a.getValue();
            b.append("\n## ").append(i.id).append(": ").append(stale.contains(i.id) ? "Can't tell" : i.settled()).append("\n\n> ").append(line(q.get("text"))).append("\n\n");
            if (stale.contains(i.id)) b.append("**STALE:** the quoted code has changed since this was judged as ").append(i.settled()).append(". Judge it again.\n\n");
            b.append(line(i.reason)).append("\n\n");
            if (i.missing != null) b.append("**Missing:** ").append(line(i.missing)).append("\n\n");
            if (i.review != null) {
                b.append("**Review by ").append(line(i.review.by)).append(":** ").append(i.review.verdict).append(i.review.verdict.equals(i.verdict) ? "" : " (proposed: " + i.verdict + ")").append(i.review.conflict ? ". Conflicts with what the code does today" : "").append('.');
                if (i.review.note != null) b.append(' ').append(line(i.review.note)); b.append("\n\n");
            }
            for (var e : i.evidence) {
                var k = checked.get(e);
                b.append("- `").append(e.code()).append("` ").append(one("select file from code_index where id=?", e.code())).append(':').append(k.line());
                String sure = i.flows.stream().map(f -> { try { return one("select confidence from flow_step where flow_id=? and method_id=?", f, e.code()); } catch (SQLException x) { throw new IllegalStateException(x); } }).filter(Objects::nonNull).min(Comparator.comparing(Model.Sure::valueOf)).orElse(null);
                if (k.changed()) b.append(" **changed since**"); else if (sure != null && !sure.equals("CERTAIN")) b.append(" (may run: capmap found several possible targets, or a library is missing)");
                b.append("\n\n  ~~~~java\n").append(e.quote().strip().indent(2)).append("  ~~~~\n");
            }
            if (!i.flows.isEmpty()) { b.append("\nFlows:\n\n"); for (String f : i.flows) flow(b, f); }
            if (i.verdict.equals("No evidence found")) {
                b.append("Searched for: ").append(((List<?>) q.get("code_words")).stream().map(String::valueOf).collect(Collectors.joining(", ")));
                List<?> none = (List<?>) q.get("words_not_in_code"); if (!none.isEmpty()) b.append(". Not found anywhere in the flows: ").append(none.stream().map(String::valueOf).collect(Collectors.joining(", ")));
                b.append(".\n\nClosest flows, for the reviewer to rule out:\n\n");
                for (Object o : ((List<?>) q.get("candidates")).stream().limit(3).toList()) flow(b, (String) ((Map<?, ?>) o).get("flow"));
            }
        }
        List<String> limits = Store.info(db, "warning");
        b.append("\n## What this check cannot see\n\n- A search finds only what it is asked for. \"No evidence found\" is not proof that a feature does not exist.\n- Rules inside MyBatis XML, stored procedures and aspects are not read.\n");
        for (String w : limits) b.append("- ").append(line(w)).append('\n');
        return b.toString();
    }
    private void flow(StringBuilder b, String id) throws SQLException {
        String sure = one("select confidence from flow where id=?", id);
        b.append("- `").append(one("select kind||' '||trigger from flow where id=?", id)).append("` (").append(id).append(")");
        String c = one("select group_concat(c.name||case c.status when 'STALE' then ' (STALE)' else '' end, ', ') from capability c join capability_flow f on f.capability_id=c.id where f.flow_id=?", id);
        if (c != null) b.append(", part of: ").append(line(c));
        if (sure.equals("UNRESOLVED")) b.append(". **capmap could not follow every call here, so it may do more than shown**");
        b.append('\n');
    }
    private String one(String sql, String... args) throws SQLException {
        try (PreparedStatement q = db.prepareStatement(sql)) { for (int i = 0; i < args.length; i++) q.setString(i + 1, args[i]); try (ResultSet r = q.executeQuery()) { return r.next() ? r.getString(1) : null; } }
    }
    private static String line(Object s) { return String.valueOf(s).replaceAll("\\s+", " ").replace("|", "\\|").replace("<", "&lt;").trim(); }
}
