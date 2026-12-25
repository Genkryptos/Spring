package capmap;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.*;

/**
 * Finds the flows that may already do what each acceptance criterion asks. One flow is one document, made of its trigger,
 * rules, exits, code and the saved capabilities that describe it. This only proposes; it gives no verdict.
 */
final class Match {
    private static final int TOP = 5;
    private static final Set<String> STOP = new HashSet<>(Arrays.asList(("a an the and or but not no nor if then else when given while as at by for from in into of off on onto out over per to up with within without about after before "
            + "again all also any are be been being both can cannot could did do does doing done each every few had has have having he her here him his how i is it its itself just may me might more most must my "
            + "only other our own same shall she should so some such than that their them there these they this those through too under until upon us use used user users via was we were what where which who whom "
            + "will would you your acceptance criteria criterion scenario story able want wants need needs able allow allowed system feature").split(" ")));
    private record Doc(String id, Map<?, ?> flow, String file, Map<String, Double> terms, List<Step> steps, List<Map<String, Object>> capabilities) {}
    private record Step(double shared, Set<String> terms) {}

    private final List<Doc> docs = new ArrayList<>(); private final Map<String, Integer> df = new HashMap<>();
    private final Map<String, Set<String>> known = new HashMap<>(), stepTerms = new HashMap<>();                       // the same method is in many flows; reading it once is enough
    private final String index;

    Match(Connection db, Path out) throws Exception {
        index = Store.info(db, "fingerprint").get(0);
        Map<String, List<Map<String, Object>>> caps = new HashMap<>(); Map<String, String> about = new HashMap<>();
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("select f.flow_id,c.id,c.name,c.status,c.name||' '||c.description||' '||c.rules_json||' '||c.effects_json,c.rules_json,c.effects_json from capability c join capability_flow f on f.capability_id=c.id order by c.id")) {
            while (r.next()) {
                caps.computeIfAbsent(r.getString(1), k -> new ArrayList<>()).add(new TreeMap<>(Map.of("id", r.getString(2), "name", r.getString(3), "status", r.getString(4))));
                StringBuilder text = new StringBuilder(r.getString(3));                       // only the wording; the quotes are code and already counted
                for (int c = 6; c <= 7; c++) for (Object o : (List<?>) Json.read(r.getString(c))) text.append(' ').append(((Map<?, ?>) o).get("text"));
                about.merge(r.getString(1), text.toString(), (a, b) -> a + " " + b);
            }
        }
        Set<String> live = new HashSet<>();
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("select id from flow")) { while (r.next()) live.add(r.getString(1)); }
        List<Path> files; try (Stream<Path> s = Files.list(out.resolve("flows"))) { files = s.filter(f -> f.toString().endsWith(".json")).sorted().toList(); }
        for (Path f : files) {
            Map<?, ?> flow = (Map<?, ?>) Json.read(Files.readString(f)); String id = (String) flow.get("id");
            if (!live.remove(id)) continue;
            Map<String, Double> t = new HashMap<>(); List<Step> steps = new ArrayList<>();
            put(t, 3, (String) flow.get("trigger")); put(t, 3, about.get(id));
            for (Object o : (List<?>) flow.get("rules")) put(t, 2, (String) ((Map<?, ?>) o).get("text"));
            for (Object o : (List<?>) flow.get("exits")) put(t, 2, (String) ((Map<?, ?>) o).get("target"));
            for (Object o : (List<?>) flow.get("steps")) {
                Map<?, ?> s = (Map<?, ?>) o; double shared = 1 / (1 + 0.3 * Math.log(((Long) s.get("used_by_flows")).doubleValue()));   // code used everywhere says little about one flow
                put(t, (((Long) s.get("depth")) == 0 ? 3 : 2) * shared, (String) s.get("method")); put(t, shared, (String) s.get("source"));
                steps.add(new Step(shared, stepTerms.computeIfAbsent(s.get("method") + " " + s.get("source"), Match::terms)));
            }
            docs.add(new Doc(id, flow, "flows/" + f.getFileName(), t, steps, caps.getOrDefault(id, List.of())));
            t.keySet().forEach(k -> df.merge(k, 1, Integer::sum));
        }
        if (!live.isEmpty()) throw new IllegalArgumentException(live.size() + " flow files are missing from " + out.resolve("flows") + ". Run: capmap index <repo>");
    }
    private void put(Map<String, Double> t, double w, String text) { if (text != null) for (String x : known.computeIfAbsent(text, Match::withJoined)) t.merge(x, w, Math::max); }
    private static Set<String> withJoined(String text) {
        Set<String> out = terms(text); for (var m = JOINED.matcher(text); m.find(); ) out.add(stem((m.group(1) + m.group(2)).toLowerCase(Locale.ROOT)));
        return out;
    }
    private static final java.util.regex.Pattern JOINED = java.util.regex.Pattern.compile("(\\p{L}\\p{Ll}+)(?=(\\p{Lu}\\p{Ll}+))");      // timeout finds TimeOut

    /** Words in a common form: camelCase is split, endings are cut, stopwords dropped. */
    static Set<String> terms(String text) {
        Set<String> out = new LinkedHashSet<>();
        for (String w : text.replaceAll("(\\p{Ll}|\\d)(\\p{Lu})", "$1 $2").replaceAll("(\\p{Lu})(\\p{Lu}\\p{Ll})", "$1 $2").toLowerCase(Locale.ROOT).split("[^\\p{L}\\p{N}]+"))
            if (w.length() > 1 && !STOP.contains(w) && !w.matches("\\d+")) out.add(stem(w));
        return out;
    }
    static String stem(String w) {
        if (w.length() < 4) return w;
        if (w.endsWith("ies") || w.endsWith("ied")) w = w.substring(0, w.length() - 3) + "y";
        else if (w.matches(".*(ss|sh|ch|x|z)es")) w = w.substring(0, w.length() - 2);
        else if (w.endsWith("s") && !w.matches(".*(ss|us|is)")) w = w.substring(0, w.length() - 1);
        if (w.endsWith("ellation")) w = w.substring(0, w.length() - 6);
        else if (w.endsWith("ation") && w.length() > 6) w = w.substring(0, w.length() - 3);
        else if (w.endsWith("ing") && w.length() > 5) w = w.substring(0, w.length() - 3);
        else if (w.endsWith("ed") && w.length() > 4) w = w.substring(0, w.length() - 2);
        if (w.length() > 3 && w.charAt(w.length() - 1) == w.charAt(w.length() - 2)) w = w.substring(0, w.length() - 1);
        return w.length() > 3 && w.endsWith("e") ? w.substring(0, w.length() - 1) : w;
    }

    private double idf(String t) { return Math.log(1 + (double) docs.size() / Math.max(1, df.getOrDefault(t, 0))); }

    /** The words chosen for each criterion: {"AC1": ["coupon", "limit"]}. */
    static Map<String, List<String>> words(Path file, Story story) throws Exception {
        Object o; try { o = Json.read(Files.readString(file)); } catch (IllegalArgumentException e) { throw new IllegalArgumentException(file + " is not valid JSON: " + e.getMessage()); }
        if (!(o instanceof Map<?, ?> m)) throw new IllegalArgumentException(file + " must look like {\"AC1\": [\"coupon\", \"limit\"]}");
        Map<String, List<String>> out = new HashMap<>();
        for (var e : m.entrySet()) {
            if (story.criteria.stream().noneMatch(c -> c.id().equals(e.getKey()))) throw new IllegalArgumentException(file + ": " + e.getKey() + " is not in the story");
            if (!(e.getValue() instanceof List<?> l) || !l.stream().allMatch(x -> x instanceof String s && !terms(s).isEmpty())) throw new IllegalArgumentException(file + ": " + e.getKey() + " must be a list of words that mean something in code");
            out.put((String) e.getKey(), l.stream().map(String::valueOf).toList());
        }
        return out;
    }
    static String summary(Map<String, Object> result) {
        StringBuilder b = new StringBuilder(result.get("title") + "\n");
        for (Object o : (List<?>) result.get("criteria")) {
            Map<?, ?> c = (Map<?, ?>) o; b.append("\n").append(c.get("id")).append("  ").append(c.get("text")).append('\n');
            if (((List<?>) c.get("code_words")).isEmpty()) b.append("    no code words: these results are weak\n");
            if (!((Collection<?>) c.get("words_not_in_code")).isEmpty()) b.append("    not in any flow: ").append(String.join(", ", ((Collection<?>) c.get("words_not_in_code")).stream().map(String::valueOf).toList())).append('\n');
            if (((List<?>) c.get("candidates")).isEmpty()) b.append("    nothing found\n");
            for (Object p : (List<?>) c.get("candidates")) { Map<?, ?> f = (Map<?, ?>) p;
                b.append(String.format("    %3d  %s  %-9s %s%s%n", (Long) f.get("score"), f.get("flow"), f.get("kind"), f.get("trigger"), f.containsKey("capabilities") ? "  = " + ((List<?>) f.get("capabilities")).stream().map(x -> ((Map<?, ?>) x).get("name") + ("STALE".equals(((Map<?, ?>) x).get("status")) ? " (STALE)" : "")).collect(Collectors.joining(", ")) : "")); }
        }
        return b.toString();
    }

    Map<String, Object> run(Story story, Map<String, List<String>> words) {
        Map<String, Object> o = new LinkedHashMap<>(); List<Object> list = new ArrayList<>();
        o.put("story", story.slug); o.put("title", story.title); o.put("index", index); o.put("criteria", list);
        for (Story.Criterion c : story.criteria) list.add(criterion(c, story.title, words.getOrDefault(c.id(), List.of())));
        return o;
    }
    /** The rules, exits and lines of code that match best, each with evidence ready to copy. */
    private List<Object> places(Map<?, ?> flow, Set<String> words) {
        record Place(double score, String what, Map<?, ?> evidence) {}
        List<Place> all = new ArrayList<>(); Set<String> seen = new HashSet<>();
        for (String k : List.of("rules", "exits")) for (Object o : (List<?>) flow.get(k)) {
            Map<?, ?> m = (Map<?, ?>) o, e = (Map<?, ?>) m.get("evidence"); if (!e.containsKey("quote")) continue;
            String what = k.equals("rules") ? (String) m.get("text") : m.get("kind") + " " + m.get("op") + " " + m.get("target");
            double s = weigh(what + " " + e.get("quote"), words); if (s > 0) all.add(new Place(1.2 * s, what, e));       // prefer what is already known to be a rule or an effect
        }
        for (Object o : (List<?>) flow.get("steps")) {
            Map<?, ?> m = (Map<?, ?>) o; String source = (String) m.get("source"), file = (String) m.get("file"); int colon = file.lastIndexOf(':'), start = Integer.parseInt(file.substring(colon + 1, file.lastIndexOf('-')));
            String[] lines = source.split("\n", -1); double best = 0; int at = 0;
            for (int i = 0; i < lines.length; i++) { double s = weigh(lines[i], words); if (s > best) { best = s; at = i; } }
            String q = best == 0 ? null : Capabilities.quote(source, start, start + at); if (q == null) continue;
            Map<String, Object> e = new LinkedHashMap<>(); e.put("code", m.get("code")); e.put("file", file.substring(0, colon)); e.put("line", start + at); e.put("quote", q); e.put("hash", m.get("hash"));
            all.add(new Place(best, "code in " + m.get("method"), e));
        }
        all.sort(Comparator.comparingDouble((Place x) -> -x.score));
        return all.stream().filter(x -> seen.add(x.evidence.get("code") + "|" + x.evidence.get("quote"))).limit(4).map(x -> { Map<String, Object> m = new LinkedHashMap<>(); m.put("what", x.what); m.put("evidence", x.evidence); return (Object) m; }).toList();
    }
    private double weigh(String text, Set<String> words) { return terms(text).stream().filter(words::contains).mapToDouble(this::idf).sum(); }

    private Map<String, Object> criterion(Story.Criterion c, String context, List<String> codeWords) {
        Map<String, Double> q = new LinkedHashMap<>(); Map<String, String> written = new LinkedHashMap<>();
        for (String w : terms(context)) q.put(w, 0.3);
        for (String w : terms(c.text())) q.put(w, 1.0);
        Set<String> code = new LinkedHashSet<>(), missing = new LinkedHashSet<>();
        for (String w : codeWords) for (String t : terms(w)) { q.put(t, 2.0); code.add(t); written.putIfAbsent(t, w); }
        for (String t : code) if (!df.containsKey(t)) missing.add(written.get(t));
        record Hit(Doc doc, double score, Set<String> matched) {}
        List<Hit> hits = new ArrayList<>();
        for (Doc d : docs) {
            double s = 0; Set<String> m = new LinkedHashSet<>();
            for (var e : q.entrySet()) { Double w = d.terms.get(e.getKey()); if (w == null) continue; s += e.getValue() * idf(e.getKey()) * w; if (e.getValue() >= 1) m.add(e.getKey()); }
            // One method that covers the criterion says more than its words scattered over a flow of 500 methods.
            double best = 0;
            for (Step x : d.steps) { double b = 0; for (var e : q.entrySet()) if (x.terms.contains(e.getKey())) b += e.getValue() * idf(e.getKey()); best = Math.max(best, b * x.shared); }
            hits.add(new Hit(d, s + 2 * best, m));
        }
        hits.sort(Comparator.comparingDouble((Hit h) -> -h.score).thenComparing(h -> h.doc.id));
        double max = q.entrySet().stream().filter(e -> e.getValue() >= 1).mapToDouble(e -> e.getValue() * idf(e.getKey()) * 3).sum();
        List<Object> found = new ArrayList<>();
        for (Hit h : hits.subList(0, Math.min(TOP, hits.size()))) {
            if (h.matched.isEmpty()) break;
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("flow", h.doc.id); f.put("kind", h.doc.flow.get("kind")); f.put("trigger", h.doc.flow.get("trigger")); f.put("confidence", h.doc.flow.get("confidence"));
            f.put("score", Math.round(100 * h.score / max)); f.put("matched", h.matched); f.put("file", h.doc.file);
            if (!h.doc.capabilities.isEmpty()) f.put("capabilities", h.doc.capabilities);
            f.put("places", places(h.doc.flow, h.matched));
            found.add(f);
        }
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", c.id()); o.put("key", c.key()); o.put("text", c.text()); o.put("code_words", codeWords); o.put("words_not_in_code", missing); o.put("candidates", found);
        return o;
    }
}
