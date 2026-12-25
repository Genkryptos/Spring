package capmap;

import capmap.Model.*;
import java.util.*;
import java.util.stream.*;

/** Human summary, Markdown report and the per-flow JSON that an AI assistant reads. */
final class Report {
    static Map<String, Object> flow(Flow f, Project p, FlowBuilder fb) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", f.id); o.put("kind", f.kind); o.put("trigger", f.trigger); o.put("entry", f.entry); o.put("confidence", f.sure);
        List<Object> rules = new ArrayList<>(), steps = new ArrayList<>(); Set<String> seen = new HashSet<>();
        for (Step s : f.steps) {
            Method m = p.methods.get(s.method());
            if (p.types.get(m.type).generated) continue;
            for (Signal g : m.signals) rules.add(map("kind", g.kind(), "text", g.text(), "evidence", evidence(m.id, m.file, g.line(), m.source, m.start, m.hash), "confidence", s.sure()));
            for (String v : m.validParams) if (seen.add(v)) for (Type t : withParents(p, v)) for (Signal g : t.constraints) {
                Field d = p.fields.get(t.id + "#" + g.text().split(" ")[0]);
                rules.add(map("kind", g.kind(), "text", t.simple + "." + g.text(), "evidence", evidence(d.id(), d.file(), g.line(), d.source(), d.start(), d.hash()), "confidence", s.sure()));
            }
            if (!m.id.equals(f.entry) && (m.accessor || m.init || m.ctor && m.signals.isEmpty())) continue;
            Map<String, Object> x = map("method", m.label(), "code", m.id, "hash", m.hash, "depth", s.depth(), "file", m.file + ":" + m.start + "-" + m.end, "confidence", s.sure(), "via", s.via(),
                    "used_by_flows", fb.usedBy.get(m.id).size());
            x.put("source", m.source); steps.add(x);
        }
        o.put("rules", rules);
        o.put("exits", f.exits.stream().map(x -> { Method m = p.methods.get(x.method());
            return map("kind", x.kind(), "op", x.op(), "target", x.target(), "evidence", evidence(m.id, m.file, x.line(), m.source, m.start, m.hash), "confidence", x.sure()); }).toList());
        if (!f.cut.isEmpty()) o.put("left_out", f.cut.size() + " more methods, further away, may also run. They are not shown. Those in no other flow have a flow of kind PART; see triggers_flows.");
        if (!f.many.isEmpty()) { Map<String, Object> l = new LinkedHashMap<>(); f.many.forEach((c, to) -> l.put(c, to.size() + " implementations, each a flow of kind HANDLER")); o.put("one_of_many", l); }
        if (!f.triggers.isEmpty()) o.put("triggers_flows", f.triggers);
        if (!f.gaps.isEmpty()) o.put("gaps", f.gaps);
        o.put("steps", steps);
        return o;
    }
    /** Everything capmap save asks for, so the assistant copies evidence instead of writing it. No quote = this cannot be used as evidence. */
    private static Map<String, Object> evidence(String code, String file, int line, String source, int start, String hash) {
        Map<String, Object> e = map("code", code, "file", file, "line", line); String q = Capabilities.quote(source, start, line);
        if (q != null && !hash.isEmpty()) { e.put("quote", q); e.put("hash", hash); }
        return e;
    }
    static List<Type> withParents(Project p, String simple) {
        List<Type> l = new ArrayList<>();
        for (Type t : p.types.values()) if (t.simple.equals(simple)) { l.add(t); for (Type s : p.types.values()) if (t.supers.contains(s.simple)) l.add(s); }
        return l;
    }
    private static Map<String, Object> map(Object... kv) { Map<String, Object> m = new LinkedHashMap<>(); for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]); return m; }

    static String summary(Project p, FlowBuilder fb, Map<String, List<String>> diff) {
        StringBuilder b = new StringBuilder();
        int total = p.callsCertain + p.callsPossible + p.callsLibraryMissing + p.callsUnresolved;
        b.append(String.format("%d files, %d types, %d methods, %d flows%n", p.files, p.types.size(), p.methods.values().stream().filter(m -> !m.init).count(), fb.flows.size()));
        b.append(String.format("Calls: %d total, %.1f%% resolved, %d possible, %d into missing libraries, %d unresolved%n", total,
                total == 0 ? 100.0 : Math.floor(1000.0 * p.callsCertain / total) / 10, p.callsPossible, p.callsLibraryMissing, p.callsUnresolved));
        Map<Sure, Long> c = fb.flows.stream().collect(Collectors.groupingBy(f -> f.sure, TreeMap::new, Collectors.counting()));
        b.append("Flow confidence: ").append(c).append('\n');
        b.append("Not in any flow: "); b.append(fb.unreached().entrySet().stream().map(e -> e.getValue().size() + " " + e.getKey().toLowerCase().replace('_', ' ')).collect(Collectors.joining(", "))).append('\n');
        if (diff.get("changed").size() + diff.get("removed").size() > 0 || diff.get("added").size() < p.methods.size()) b.append(String.format("Since last run: %d added, %d changed, %d removed methods%n", diff.get("added").size(), diff.get("changed").size(), diff.get("removed").size()));
        if (!p.notWired.isEmpty()) b.append("Not started by Spring: ").append(p.notWired.size()).append(" annotated method(s), see report.md\n");
        if (p.secrets > 0) b.append("Secrets masked: ").append(p.secrets).append('\n');
        for (String w : p.warnings) b.append("WARNING: ").append(w).append('\n');
        return b.toString();
    }
    static String markdown(Project p, FlowBuilder fb, Map<String, List<String>> diff, List<String> stale) {
        StringBuilder b = new StringBuilder("# capmap report\n\n```\n" + summary(p, fb, diff) + "```\n\n## Flows\n\n| # | Kind | Trigger | Ends at | Confidence |\n|---|---|---|---|---|\n");
        for (Flow f : fb.flows) b.append(String.format("| %s | %s | `%s` | %s | %s |%n", f.id, f.kind, f.trigger.replace("|", "\\|"),
                f.exits.isEmpty() ? "response only" : f.exits.stream().map(x -> x.kind() + " " + x.op().toLowerCase() + " " + x.target()).distinct().collect(Collectors.joining(", ")).replace("|", "\\|"), f.sure));
        if (!stale.isEmpty()) { b.append("\n## Stale capabilities\n\nThe code behind these has changed. Extract them again before using them as proof.\n\n"); stale.forEach(x -> b.append("- ").append(x).append('\n')); }
        b.append("\n## Entry points Spring never starts\n\nThe annotation is there, but nothing creates the class as a bean. Usually switched-off code; if it does run, tell capmap how with the `bean` rule.\n\n");
        if (p.notWired.isEmpty()) b.append("None.\n");
        p.notWired.forEach((id, what) -> { Method m = p.methods.get(id); b.append("- ").append(what).append(": `").append(m.label()).append("` ").append(m.file).append(':').append(m.start).append('\n'); });
        b.append("\n## Not in any flow and not explained\n\nDead code, or an entry point the rules do not know.\n\n");
        var un = fb.unreached().getOrDefault("UNEXPLAINED", List.of());
        if (un.isEmpty()) b.append("None.\n"); 
        var byFile = un.stream().collect(Collectors.groupingBy(m -> m.file, TreeMap::new, Collectors.toList()));
        byFile.entrySet().stream().sorted(Comparator.comparingInt(e -> e.getValue().size())).limit(200).forEach(e -> {
            if (e.getValue().size() > 15) b.append("- ").append(e.getKey()).append(": ").append(e.getValue().size()).append(" methods (often generated code)\n");
            else for (Method m : e.getValue()) b.append("- `").append(m.label()).append("` ").append(m.file).append(':').append(m.start).append('\n');
        });
        if (byFile.size() > 200) b.append("- and ").append(byFile.size() - 200).append(" more files; query code_index where reached='UNEXPLAINED'\n");
        b.append("\n## Unresolved calls\n\n"); if (p.unresolved.isEmpty()) b.append("None.\n"); p.unresolved.forEach(u -> b.append("- `").append(u).append("`\n"));
        b.append("\n## Calls with no implementation in this repo\n\n");
        var gaps = fb.flows.stream().flatMap(f -> f.gaps.stream()).filter(g -> g.endsWith("in this repo")).distinct().toList();
        if (gaps.isEmpty()) b.append("None.\n"); gaps.forEach(g -> b.append("- ").append(g).append('\n'));
        b.append("\n## Used by the most flows (likely shared code)\n\n");
        p.methods.values().stream().filter(m -> !m.accessor && !m.init && fb.usedBy.containsKey(m.id) && fb.usedBy.get(m.id).size() > 2)
                .sorted(Comparator.comparingInt((Method m) -> -fb.usedBy.get(m.id).size()).thenComparing(m -> m.id)).limit(15)
                .forEach(m -> b.append("- `").append(m.label()).append("` in ").append(fb.usedBy.get(m.id).size()).append(" flows\n"));
        return b.toString();
    }
    private Report() {}
}
