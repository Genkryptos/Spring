package capmap;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.*;

/**
 * Turns a judged story into a report. Whoever judged it, any AI model or a person, this writes down what they said and what could be
 * checked. It never refuses: a claim that does not hold is recorded as not proven, with the reason, and is kept apart from the rest.
 */
final class Check {
    /** problems = how many remarks the report holds. */
    record Result(String story, String markdown, List<String> problems) {}
    private record Review(String by, String verdict, boolean conflict, String note) {}
    /** One thing the criterion asks for. met is YES, PARTLY, NO or UNSEEN. */
    private record Demand(String text, String met, String note, List<Capabilities.Evidence> evidence) {}
    private static final class Item {
        String id, verdict, reason, missing; Review review; Item second; boolean bare, stale, reworded, judged = true;
        final List<String> flows = new ArrayList<>(), searched = new ArrayList<>(), problems = new ArrayList<>(), limits = new ArrayList<>(); final List<Demand> demands = new ArrayList<>(); final Map<Capabilities.Evidence, Proof> proof = new LinkedHashMap<>();
        String settled() { return review != null ? review.verdict : verdict; }
        boolean claims(String v) { return "Exists".equals(v) || "Extend".equals(v); }
        /** A person may confirm without evidence; anyone else needs it. */
        boolean unproven() { return review == null && claims(verdict) && (bare || proof.isEmpty()); }
        String shown() { return !judged ? "Not judged" : stale || reworded ? "Can't tell" : unproven() ? verdict + ", not proven" : settled(); }
        /** What this run says, whatever a person made of it. Null if it says nothing that still holds. */
        String proposed() { return !judged || stale || reworded ? null : claims(verdict) && (bare || proof.isEmpty()) ? verdict + ", not proven" : verdict; }
        /** Null if there is nothing to compare. */
        Boolean agree() { return second == null || proposed() == null || second.proposed() == null ? null : proposed().equals(second.proposed()); }
        /** The code does it, but only under conditions that the story does not mention. A person decides whether that is good enough. */
        boolean limited() { return !limits.isEmpty() && shown().startsWith("Exists"); }
        /** Nothing does it, says the proposal, but it quotes code. That code may be a start that nothing uses yet, so a person should look. */
        boolean nearby() { return review == null && shown().equals("No evidence found") && !proof.isEmpty(); }
        String counted() { return !judged ? "not judged" : unproven() && !stale && !reworded ? "not proven" : shown(); }
    }
    /** Evidence that was found. changed = it was right once, but the code is different now. */
    private record Proof(String code, String file, int line, boolean changed) {}

    private final Connection db; private final Capabilities caps; private final Rules rules; private final List<String> general = new ArrayList<>();
    private Sources sources; private String noSources; private Path[] own;
    private static final String FIRST = ".check.json", SECOND = ".second.check.json";
    private final Map<Map<Object, Object>, Map<String, String>> fill = new IdentityHashMap<>(); private final Map<String, List<String>> hits = new HashMap<>();
    Check(Connection db, Rules rules) { this.db = db; this.rules = rules; caps = new Capabilities(db); }

    static Path matchFile(Path out, String story) { return out.resolve("stories").resolve(story + ".match.json"); }

    /**
     * storyFile may be null if the story was matched. Throws only if a file cannot be read. Keys and hashes that the check file does not
     * have yet are added to it, so that a later change of the story or the code is noticed. If a second run was recorded next to it, in
     * NAME.second.check.json, the report says where the two disagree. Only the first file holds reviews.
     */
    Result report(Path file, Path storyFile, Path out) throws Exception {
        String name = file.getFileName().toString();
        if (name.endsWith(SECOND)) { Path first = file.resolveSibling(name.replace(SECOND, FIRST)); if (Files.isRegularFile(first)) { file = first; name = first.getFileName().toString(); } }
        Path other = name.endsWith(FIRST) && !name.endsWith(SECOND) ? file.resolveSibling(name.replace(FIRST, SECOND)) : null; if (other != null && !Files.isRegularFile(other)) other = null;
        Map<?, ?> m = object(file); keys(m, general, "story", "judged_by", "criteria"); Story s = storyFile == null ? null : Story.read(storyFile);
        String story = m.get("story") instanceof String x ? Story.slug(x) : s != null ? s.slug : Story.slug(file.getFileName().toString().replaceFirst("(\\.check)?\\.json$", ""));
        if (s != null && !s.slug.equals(story)) { general.add("the check file is for the story \"" + story + "\", but the story file is called " + s.slug); story = s.slug; }
        Path mf = matchFile(out, story); Map<?, ?> match = Files.exists(mf) ? object(mf) : null;
        if (s == null && match == null) throw new Capabilities.Invalid(List.of("name the story file too: capmap report " + file + " <story file>"));
        Map<String, Map<?, ?>> asked = new LinkedHashMap<>(); String title = s != null ? s.title : (String) match.get("title");
        if (match != null) for (Object o : (List<?>) match.get("criteria")) asked.put((String) ((Map<?, ?>) o).get("id"), (Map<?, ?>) o);
        if (s != null) {                                                                             // the story itself decides; an earlier match only adds what it found
            Map<String, Map<?, ?>> found = asked; asked = new LinkedHashMap<>(); boolean fresh = match != null && Objects.equals(match.get("index"), Store.info(db, "fingerprint").get(0));
            for (Story.Criterion c : s.criteria) { Map<?, ?> k = found.get(c.id()); asked.put(c.id(), fresh && k != null && c.key().equals(k.get("key")) ? k : Map.of("id", c.id(), "key", c.key(), "text", c.text(), "code_words", List.of(), "words_not_in_code", List.of(), "candidates", List.of())); }
        } else if (!Objects.equals(match.get("index"), Store.info(db, "fingerprint").get(0))) general.add("the code was indexed again after this story was matched, so the suggested flows may be out of date");
        own = new Path[]{file, storyFile, other};

        Map<String, Item> items = judged(m, asked, general, out); String judge = judge(m), judge2 = null; Map<?, ?> m2 = null; Map<String, Item> again = Map.of();
        for (String id : asked.keySet()) if (!items.containsKey(id)) { Item i = new Item(); i.id = id; i.judged = false; i.verdict = "Not judged"; i.reason = "The check file says nothing about this criterion."; items.put(id, i); }
        if (other != null) {
            List<String> bad = new ArrayList<>();
            try {
                m2 = object(other); keys(m2, bad, "story", "judged_by", "criteria"); judge2 = judge(m2);
                if (m2.get("story") instanceof String x && !Story.slug(x).equals(story)) bad.add("it is for the story \"" + Story.slug(x) + "\"");
                again = judged(m2, asked, bad, out);
                if (!again.isEmpty() && again.values().stream().allMatch(i -> same(i, items.get(i.id)))) { bad.add("it is a copy of the first, so it says nothing new and was left out"); again = Map.of(); m2 = null; }
            } catch (Capabilities.Invalid e) { bad.add("it could not be read: " + String.join("; ", e.problems)); m2 = null; }
            for (Item i : again.values()) { items.get(i.id).second = i; if (i.review != null) i.problems.add("its review was left out: a review belongs in " + name); }
            for (String x : bad) general.add("second run: " + x);
        }
        List<String> words = Stream.concat(items.values().stream(), again.values().stream()).flatMap(i -> i.searched.stream()).distinct().toList();
        if (!words.isEmpty()) { if (sources(out) != null) hits.putAll(sources.search(words)); else general.add("the words were not searched for: " + noSources); }

        String md = markdown(title, judge, judge2, asked, items, m2 != null);
        complete(m, file); if (m2 != null) complete(m2, other);
        List<String> all = new ArrayList<>(general);
        for (String id : asked.keySet()) { Item i = items.get(id); if (!i.judged) all.add(id + ": not judged"); if (i.stale) all.add(id + ": STALE"); for (String p : i.problems) all.add(id + ": " + p); if (i.second != null) for (String p : i.second.problems) all.add(id + ", second run: " + p); }
        return new Result(story, md, all);
    }
    private static String judge(Map<?, ?> m) { return m.get("judged_by") instanceof String by && !by.isBlank() ? by : null; }
    private Map<String, Item> judged(Map<?, ?> m, Map<String, Map<?, ?>> asked, List<String> bad, Path out) throws Exception {
        Map<String, Item> items = new LinkedHashMap<>();
        for (Object o : Capabilities.list(m, "criteria", "", bad)) {
            if (!(o instanceof Map<?, ?> c)) { bad.add("criteria holds something that is not an object"); continue; }
            String id = Capabilities.text(c, "id", "one of the criteria: ", bad); if (id == null) continue;
            if (!asked.containsKey(id)) bad.add(id + " was judged, but is not in the story");
            else if (items.containsKey(id)) bad.add(id + " was judged twice; this is the first one");
            else items.put(id, item(id, c, asked.get(id), out));
        }
        return items;
    }
    /** Two separate runs never explain a verdict in the same words. */
    private static boolean same(Item a, Item b) { return !a.reason.equals("No reason given.") && a.reason.equals(b.reason) && a.verdict.equals(b.verdict); }
    /** Adds the missing keys and hashes of this file. */
    private void complete(Map<?, ?> m, Path file) throws Exception {
        if (complete(m)) { Path tmp = Files.writeString(file.resolveSibling(file.getFileName() + ".tmp"), Json.write(m)); Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
    }
    @SuppressWarnings("unchecked")
    private boolean complete(Object o) {
        boolean changed = false; if (o instanceof List<?> l) for (Object x : l) changed |= complete(x); if (o instanceof Map<?, ?> x) for (Object y : x.values()) changed |= complete(y);
        Map<String, String> add = o instanceof Map<?, ?> ? fill.get(o) : null; if (add == null) return changed;
        Map<Object, Object> to = (Map<Object, Object>) o, rest = new LinkedHashMap<>(to); to.clear();
        if (rest.containsKey("id")) { to.put("id", rest.get("id")); if (add.containsKey("key")) to.put("key", add.get("key")); }                                          // the key goes next to the id
        rest.forEach(to::putIfAbsent); to.putAll(add); return true;
    }
    /** Made only when needed: it wants the repository to be here, which a report on indexed methods alone does not. Null if that fails. */
    private Sources sources(Path out) throws Exception {
        if (sources == null && noSources == null) try { sources = new Sources(db, out, rules, own); } catch (Capabilities.Invalid e) { noSources = String.join("; ", e.problems); }
        return sources;
    }

    /** Models write the same verdict in different ways. Null if it is none of them. */
    private static String verdict(String v) {
        return switch (v.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "")) {
            case "exists", "exist" -> "Exists"; case "extend", "extends", "partial" -> "Extend"; case "new" -> "New";
            case "noevidencefound", "noevidence", "notfound" -> "No evidence found"; case "canttell", "cannottell" -> "Can't tell"; default -> null; };
    }

    @SuppressWarnings("unchecked")
    private Item item(String id, Map<?, ?> c, Map<?, ?> asked, Path out) throws Exception {
        Item i = new Item(); i.id = id; List<String> bad = i.problems; keys(c, bad, "id", "key", "verdict", "demands", "limits", "reason", "missing", "flows", "evidence", "searched", "review");
        if (c.get("key") == null) fill.put((Map<Object, Object>) c, new HashMap<>(Map.of("key", (String) asked.get("key"))));
        else if (!Objects.equals(c.get("key"), asked.get("key"))) { i.reworded = true; bad.add("the wording of this criterion changed after it was judged; judge it again and leave out key"); }
        List<String> about = new ArrayList<>(); i.review = review(c.get("review"), about);
        boolean parts = c.get("demands") instanceof List<?> l && !l.isEmpty(); if (c.get("demands") != null && !parts) bad.add("demands is not a list with something in it, so it was ignored");
        String said = parts && c.get("verdict") == null ? null : Capabilities.text(c, "verdict", "", bad); i.verdict = said == null ? null : verdict(said);
        if (parts) {
            demands(i, (List<?>) c.get("demands"), out); String sum = sum(i.demands);
            if (said != null && !sum.equals(i.verdict)) bad.add("the verdict given is \"" + Extractor.oneLine(said, 60) + "\", but its own demands add up to " + sum);
            i.verdict = sum; i.bare = sum.equals("Exists") && i.demands.stream().anyMatch(d -> d.evidence.stream().noneMatch(i.proof::containsKey));
        }
        if (i.verdict == null) { if (said != null) bad.add("the verdict \"" + Extractor.oneLine(said, 60) + "\" is not one capmap knows"); i.verdict = "Can't tell"; }
        if (i.verdict.equals("New")) { bad.add("the proposal says New, which only a person can confirm, in review"); i.verdict = "No evidence found"; }
        i.reason = Capabilities.text(c, "reason", "", bad); if (i.reason == null) i.reason = "No reason given.";
        if (c.get("missing") != null) i.missing = Capabilities.text(c, "missing", "", bad);
        if (c.get("flows") != null) for (Object f : Capabilities.list(c, "flows", "", bad)) { if (f instanceof String s && caps.flowExists(s)) i.flows.add(s); else bad.add("flow " + f + " is not in the index"); }
        notes(i, c, bad);
        bad.addAll(about); quotes(i, c, "", out);

        if (i.claims(i.settled()) && i.proof.isEmpty() && (i.review != null || i.demands.isEmpty())) bad.add((i.review != null ? "confirmed" : i.verdict) + " without a quote that could be checked");
        if (i.verdict.equals("Extend") && i.missing == null && i.demands.isEmpty()) bad.add("Extend, but it does not say what is missing");
        if (i.verdict.equals("Exists") && i.missing != null) bad.add("something is missing, so Extend may be the better verdict");
        if (i.verdict.equals("No evidence found")) {
            if (i.searched.isEmpty() && ((List<?>) asked.get("code_words")).isEmpty()) bad.add("it does not say which words were searched for");
        }
        return i;
    }
    /** The review is read before this, because it decides whether a hash may be filled in. */
    private void demands(Item i, List<?> l, Path out) throws Exception {
        for (int n = 0; n < l.size(); n++) {
            String at = "demands[" + n + "]"; List<String> bad = new ArrayList<>();
            if (!(l.get(n) instanceof Map<?, ?> d)) { i.problems.add(at + " is not an object, so it was ignored"); continue; }
            keys(d, bad, "demand", "met", "note", "evidence", "limits", "searched"); notes(i, d, bad); String text = Capabilities.text(d, "demand", "", bad), met = met(d.get("met"));
            if (met == null) { bad.add("met is not yes, partly, no or can't see"); met = "UNSEEN"; }
            for (String x : bad) i.problems.add(at + ": " + x);
            Demand k = new Demand(text == null ? "Demand " + (n + 1) : text, met, d.get("note") instanceof String t && !t.isBlank() ? t : null, quotes(i, d, at, out)); i.demands.add(k);
            if (Set.of("YES", "PARTLY").contains(met) && k.evidence.stream().noneMatch(i.proof::containsKey)) i.problems.add(at + " is said to be " + (met.equals("YES") ? "met" : "partly met") + ", without a quote that could be checked");
        }
    }
    /** Limits and searched words belong to the criterion, but assistants also write them next to a demand. Neither is lost. */
    private static void notes(Item i, Map<?, ?> c, List<String> bad) {
        if (c.get("limits") != null) for (Object x : Capabilities.list(c, "limits", "", bad)) if (x instanceof String t && !t.isBlank()) { if (!i.limits.contains(t)) i.limits.add(t); } else bad.add("limits holds something that is not text");
        if (c.get("searched") != null) for (Object w : Capabilities.list(c, "searched", "", bad)) if (w instanceof String s && s.replaceAll("[^\\p{L}\\p{N}]", "").length() > 2) { if (!i.searched.contains(s.trim())) i.searched.add(s.trim()); } else bad.add("searched: " + w + " is too short to search for");
    }
    private static String met(Object o) {
        return switch (String.valueOf(o).toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "")) {
            case "yes", "true", "met" -> "YES"; case "partly", "partial", "partially", "differs" -> "PARTLY"; case "no", "false", "notmet" -> "NO"; case "cantsee", "cannotsee", "canttell", "cannottell", "unknown" -> "UNSEEN"; default -> null; };
    }
    /** The verdict that follows from the demands. An assistant that adds them up itself tends to let a side remark lower it. */
    private static String sum(List<Demand> l) {
        Set<String> s = l.stream().map(Demand::met).collect(Collectors.toSet());
        if (s.equals(Set.of("YES"))) return "Exists"; if (s.contains("PARTLY") || s.contains("YES") && s.contains("NO")) return "Extend"; return s.equals(Set.of("NO")) ? "No evidence found" : "Can't tell";
    }
    @SuppressWarnings("unchecked")
    private List<Capabilities.Evidence> quotes(Item i, Map<?, ?> from, String at, Path out) throws Exception {
        List<Capabilities.Evidence> l = new ArrayList<>(); List<String> bad = new ArrayList<>(); if (from.get("evidence") == null) return l;
        Capabilities.evidence(at, Capabilities.list(from, "evidence", at.isEmpty() ? "" : at + ".", bad), l, bad, true); for (String x : bad) i.problems.add(x.replaceFirst("^\\.", ""));
        for (var e : l) proof(i, e, (Map<Object, Object>) ((List<?>) from.get("evidence")).get(Integer.parseInt(e.item().replaceAll(".*\\[(\\d+)]$", "$1"))), out);
        return l;
    }
    private void proof(Item i, Capabilities.Evidence e, Map<Object, Object> json, Path out) throws Exception {
        Capabilities.Check k; String code = e.code(), hash = e.hash(), file = e.file(), item = e.item().replaceFirst("^\\.", "") + ": ";
        if (code != null) { k = caps.check(e, null); if (hash == null) hash = one("select hash from code_index where id=?", code); file = one("select file from code_index where id=?", code); }
        else if (sources(out) == null) { i.problems.add(item + "not checked: " + noSources); return; }
        else { var f = sources.check(e); k = f.check(); code = f.code(); hash = f.hash(); file = sources.inRepo(e.file()); }
        if (k.reason() != null && !k.changed()) { Secrets s = new Secrets(rules); i.problems.add(item + s.maskText(s.mask(k.reason()), false)); return; }       // it may hold a quote
        i.proof.put(e, new Proof(code, file, k.line(), k.changed())); if (k.changed()) i.stale = true;
        if (e.hash() != null) return;
        if (i.review != null) { i.problems.add(item + "added after the review, or reviewed before the first report; " + line(i.review.by) + " may not have seen it"); return; }     // no hash, so that this is not forgotten
        Map<String, String> add = new LinkedHashMap<>(); if (e.code() == null && code != null) add.put("code", code); add.put("hash", hash); fill.put(json, add);
    }
    private Review review(Object o, List<String> bad) {
        if (o == null) return null;
        if (!(o instanceof Map<?, ?> r)) { bad.add("the review is not an object, so it was left out"); return null; }
        List<String> b = new ArrayList<>(); keys(r, b, "by", "verdict", "conflict", "note");
        String by = Capabilities.text(r, "by", "", b), said = Capabilities.text(r, "verdict", "", b), v = said == null ? null : verdict(said);
        if (said != null && v == null) b.add("the verdict \"" + Extractor.oneLine(said, 60) + "\" is not one capmap knows");
        if (r.get("conflict") != null && !(r.get("conflict") instanceof Boolean)) b.add("conflict is not true or false");
        for (String x : b) bad.add("review: " + x);
        if (by == null || v == null) { bad.add("the review was left out, because it needs a name and a verdict"); return null; }
        return new Review(by, v, Boolean.TRUE.equals(r.get("conflict")), r.get("note") instanceof String n && !n.isBlank() ? n : null);
    }
    private static void keys(Map<?, ?> m, List<String> bad, String... known) { for (Object k : m.keySet()) if (!List.of(known).contains(k)) bad.add("\"" + Extractor.oneLine(String.valueOf(k), 40) + "\" is not a known key, so it was ignored"); }
    private static Map<?, ?> object(Path f) throws Exception {
        try { if (Json.read(Files.readString(f).strip().replaceFirst("^```\\w*\\s*", "").replaceFirst("\\s*```$", "")) instanceof Map<?, ?> m) return m; }                  // some models wrap a file in a code fence
        catch (IllegalArgumentException e) { throw new Capabilities.Invalid(List.of("not valid JSON: " + e.getMessage())); }
        catch (java.nio.charset.CharacterCodingException e) { throw new Capabilities.Invalid(List.of("not UTF-8 text")); }
        throw new Capabilities.Invalid(List.of("must be one JSON object"));
    }

    // ---- the report ----
    private String markdown(String title, String judge, String judge2, Map<String, Map<?, ?>> asked, Map<String, Item> items, boolean twice) throws SQLException {
        Map<String, Long> count = new LinkedHashMap<>();
        for (String v : List.of("Exists", "Extend", "New", "No evidence found", "Can't tell", "not proven", "not judged")) { long n = items.values().stream().filter(i -> i.counted().equals(v)).count(); if (n > 0) count.put(v, n); }
        long confirmed = items.values().stream().filter(i -> i.review != null && !i.stale && !i.reworded).count(), conflicts = items.values().stream().filter(i -> i.review != null && i.review.conflict).count(), problems = items.values().stream().filter(i -> !i.problems.isEmpty()).count();
        StringBuilder b = new StringBuilder("# " + line(title) + "\n\n");
        b.append(items.size()).append(items.size() == 1 ? " criterion: " : " criteria: ").append(count.entrySet().stream().map(e -> e.getValue() + " " + e.getKey()).collect(Collectors.joining(", "))).append(".\n\n");
        b.append(confirmed == items.size() ? "**Every verdict is confirmed by a person.**" : "**" + confirmed + " of " + items.size() + " verdicts confirmed by a person.** The others are proposals.");
        if (conflicts > 0) b.append(" **").append(conflicts).append(conflicts == 1 ? " conflicts" : " conflict").append(" with what the code does today.**");
        long limited = items.values().stream().filter(i -> i.limited() && i.review == null).count(); if (limited > 0) b.append(" **").append(limited).append(limited == 1 ? " exists" : " exist").append(" only with limits: is that good enough?**");
        List<String> near = items.values().stream().filter(Item::nearby).map(i -> i.id).toList(); if (!near.isEmpty()) b.append(" **No evidence found, but nearby code quoted: ").append(String.join(", ", near)).append(". Is it a start?**");
        if (problems > 0) b.append(" **capmap has remarks on ").append(problems).append(", see below.**");
        if (judge != null) b.append("\n\nProposed by ").append(line(judge)).append('.');
        if (twice) {
            long both = items.values().stream().filter(i -> i.agree() != null).count(), same = items.values().stream().filter(i -> Boolean.TRUE.equals(i.agree())).count();
            List<String> open = items.values().stream().filter(i -> Boolean.FALSE.equals(i.agree()) && i.review == null).map(i -> i.id).toList();
            b.append("\n\n**Judged twice").append(judge2 == null ? "" : ", the second time by " + line(judge2)).append(": both runs agree on ").append(same).append(" of ").append(both).append(both == items.size() ? "" : " that can be compared").append(".**");
            if (!open.isEmpty()) b.append(" **Check first: ").append(String.join(", ", open)).append(".**"); b.append(" The verdicts shown are those of the first run. Agreement is not proof: two runs can make the same mistake.");
        }
        if (!general.isEmpty()) { b.append("\n\nRemarks on the check file:\n"); for (String g : general) b.append("\n- ").append(line(g)); }
        b.append("\n\n| | Criterion | Verdict | Status |\n|---|---|---|---|\n");
        for (var a : asked.entrySet()) { Item i = items.get(a.getKey());
            b.append("| ").append(i.id).append(" | ").append(line(a.getValue().get("text"))).append(" | **").append(i.shown()).append("**").append(i.limited() ? ", with limits" : i.nearby() ? ", nearby code" : "").append(i.review != null && i.review.conflict ? ", conflict" : "")
                    .append(" | ").append(!i.judged ? "Open" : i.reworded ? "Story changed, check again" : i.stale ? "STALE, check again" : (i.review != null ? "Confirmed by " + line(i.review.by) : "Proposed" + (!twice ? "" : i.agree() == null ? ", one run only" : i.agree() ? ", both runs agree" : ", **runs disagree**: " + i.second.proposed())) + (i.problems.isEmpty() ? "" : ", see remarks")).append(" |\n"); }

        for (var a : asked.entrySet()) {
            Item i = items.get(a.getKey()); Map<?, ?> q = a.getValue();
            tidy(b); b.append("\n## ").append(i.id).append(": ").append(i.shown()).append("\n\n> ").append(line(q.get("text"))).append("\n\n");
            if (i.stale) b.append("**STALE:** the quoted code has changed since this was judged as ").append(i.settled()).append(". Judge it again.\n\n");
            if (i.reworded) b.append("**Story changed** since this was judged as ").append(i.settled()).append(". Judge it again.\n\n");
            b.append(line(i.reason)).append("\n\n");
            if (i.missing != null) b.append("**Missing:** ").append(line(i.missing)).append("\n\n");
            if (i.review != null) {
                b.append("**Review by ").append(line(i.review.by)).append(":** ").append(i.review.verdict).append(i.review.verdict.equals(i.verdict) ? "" : " (proposed: " + i.verdict + ")").append(i.review.conflict ? ". Conflicts with what the code does today" : "").append('.');
                if (i.review.note != null) b.append(' ').append(line(i.review.note)); b.append("\n\n");
            }
            if (!i.problems.isEmpty()) { b.append("**Remarks by capmap:**\n\n"); for (String p : i.problems) b.append("- ").append(line(p)).append('\n'); b.append('\n'); }
            demands(b, i);
            if (i.settled().equals("No evidence found") && !i.proof.isEmpty() && i.demands.isEmpty()) b.append("Nearest code, which does not do this, says the proposal:\n\n");
            evidence(b, i, rest(i));
            if (!i.flows.isEmpty()) { b.append("\nFlows:\n\n"); for (String f : i.flows) flow(b, f); }
            if (!i.searched.isEmpty() && !hits.isEmpty()) { if (!i.demands.isEmpty()) tidy(b); b.append(i.proof.isEmpty() && i.flows.isEmpty() && i.demands.isEmpty() ? "" : "\n"); searched(b, i); }
            if (i.verdict.equals("No evidence found") && !((List<?>) q.get("code_words")).isEmpty()) {
                if (!i.searched.isEmpty()) b.append('\n');
                b.append("Searched for: ").append(((List<?>) q.get("code_words")).stream().map(String::valueOf).collect(Collectors.joining(", ")));
                List<?> none = (List<?>) q.get("words_not_in_code"); if (!none.isEmpty()) b.append(". Not found anywhere in the flows: ").append(none.stream().map(String::valueOf).collect(Collectors.joining(", ")));
                b.append(".\n\nClosest flows, for the reviewer to rule out:\n\n");
                for (Object o : ((List<?>) q.get("candidates")).stream().limit(3).toList()) flow(b, (String) ((Map<?, ?>) o).get("flow"));
            }
            if (twice) { tidy(b); second(b, i); }
        }
        List<String> limits = Store.info(db, "warning");
        tidy(b); b.append("\n## What this check cannot see\n\n- A search finds only what it is asked for. \"No evidence found\" is not proof that a feature does not exist.\n- Flows leave out MyBatis XML, stored procedures and aspects. A quote from such a file is checked, but not whether it runs.\n");
        for (String w : limits) b.append("- ").append(line(w)).append('\n');
        return b.toString();
    }
    private void second(StringBuilder b, Item i) throws SQLException {
        Item t = i.second; b.append("\n**Second run:** ");
        if (t == null) { b.append("it does not judge this criterion.\n"); return; }
        if (t.proposed() == null) b.append(t.stale ? "STALE, the code it quotes has changed" : "the story changed after it").append(". Judge it again.\n");
        else if (Boolean.TRUE.equals(i.agree())) b.append("also ").append(t.proposed()).append(".\n");
        else {
            b.append(t.proposed()).append(". ").append(line(t.reason)).append('\n');
            if (t.missing != null) b.append("\nMissing, says the second run: ").append(line(t.missing)).append('\n');
            if (!t.demands.isEmpty() || !t.limits.isEmpty()) { b.append('\n'); demands(b, t); }
            if (!rest(t).isEmpty()) { b.append('\n'); evidence(b, t, rest(t)); }
            if (!t.searched.isEmpty() && !hits.isEmpty()) { b.append('\n'); searched(b, t); }
        }
        if (!t.problems.isEmpty()) { b.append("\nRemarks by capmap on the second run:\n\n"); for (String p : t.problems) b.append("- ").append(line(p)).append('\n'); }
    }
    private void demands(StringBuilder b, Item i) throws SQLException {
        for (Demand d : i.demands) {
            b.append("**").append(switch (d.met) { case "YES" -> "Met"; case "PARTLY" -> "Partly met"; case "NO" -> "Not found"; default -> "Can't see"; }).append(":** ").append(line(d.text)); if (d.note != null) b.append(" - ").append(line(d.note)); b.append("\n\n");
            List<Capabilities.Evidence> l = d.evidence.stream().filter(i.proof::containsKey).toList(); evidence(b, i, l); if (!l.isEmpty()) b.append('\n');
        }
        if (!i.limits.isEmpty()) { b.append("**Limits**, which the criterion does not mention:\n\n"); for (String x : i.limits) b.append("- ").append(line(x)).append('\n'); b.append('\n'); }
    }
    /** Leaves one line break at the end. */
    private static void tidy(StringBuilder b) { while (b.length() > 1 && b.charAt(b.length() - 1) == '\n' && b.charAt(b.length() - 2) == '\n') b.setLength(b.length() - 1); }
    /** Evidence for the whole criterion rather than for one demand. */
    private static List<Capabilities.Evidence> rest(Item i) { return i.proof.keySet().stream().filter(e -> i.demands.stream().noneMatch(d -> d.evidence.contains(e))).toList(); }
    private void evidence(StringBuilder b, Item i, List<Capabilities.Evidence> which) throws SQLException {
        for (var x : which) {
            Proof p = i.proof.get(x); String code = p.code;
            b.append("- "); if (code != null) b.append('`').append(code).append("` ").append(p.file); else b.append('`').append(p.file).append('`'); b.append(':').append(p.line);
            String sure = code == null ? null : i.flows.stream().map(f -> { try { return one("select confidence from flow_step where flow_id=? and method_id=?", f, code); } catch (SQLException e) { throw new IllegalStateException(e); } }).filter(Objects::nonNull).min(Comparator.comparing(Model.Sure::valueOf)).orElse(null);
            if (p.changed) b.append(" **changed since**"); else if (sure != null && !sure.equals("CERTAIN")) b.append(" (may run: capmap found several possible targets, or a library is missing)");
            else if (code != null && one("select 1 from code_index where id=? and reached in ('UNEXPLAINED','NOT_WIRED')", code) != null) b.append(" (**capmap found nothing that runs this code**)");
            b.append("\n\n  ~~~~").append(p.file.replaceAll(".*[./]", "").replace("yml", "yaml")).append('\n').append(x.quote().strip().indent(2)).append("  ~~~~\n");
        }
    }
    private void searched(StringBuilder b, Item i) {
        b.append("Searched in every file of the application:\n\n");
        for (String w : i.searched) { List<String> f = hits.get(w); b.append("- ").append(line(w)).append(": ").append(f.isEmpty() ? "in no file" : f.size() + (f.size() == 1 ? " file, " : " files, ") + (f.size() > 3 ? "such as " : "") + f.stream().limit(3).map(x -> "`" + x + "`").collect(Collectors.joining(", "))).append('\n'); }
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
