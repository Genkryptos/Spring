package capmap;

import capmap.Model.*;
import java.util.*;
import java.util.stream.*;

/** Turns calls into edges (applying Spring wiring) and walks them from every entry point to its exits. */
final class FlowBuilder {
    private final Project p; private final Rules rules;
    final List<Edge> edges = new ArrayList<>();
    final List<Flow> flows = new ArrayList<>();
    final Map<String, Set<String>> usedBy = new HashMap<>();
    private final Map<String, List<Edge>> out = new HashMap<>();
    private final Map<String, List<Exit>> exits = new HashMap<>();
    private final Map<String, List<String>> gaps = new HashMap<>();

    FlowBuilder(Project p, Rules rules) { this.p = p; this.rules = rules; }

    void run() {
        beans();
        for (Method m : p.methods.values()) for (Call c : m.calls) link(m, c);
        for (Method m : p.methods.values()) callbacks(m);
        beforeHandlers();
        for (Method m : p.methods.values()) entries(m);
        long hidden = flows.stream().filter(f -> f.kind.equals("CALLBACK") && p.types.get(p.methods.get(f.entry).type).ann(Set.of("RestController", "Controller")) != null).count();
        if (hidden > 0) p.warnings.add(hidden + " controller methods implement an interface that is not in the source, probably generated from OpenAPI, so their URLs are unknown. "
                + "Build the project first so target/generated-sources exists, then index again.");
        flows.sort(Comparator.comparing((Flow f) -> f.kind).thenComparing(f -> f.trigger).thenComparing(f -> f.entry));
        keys(); for (Flow f : flows) trace(f);
        for (Flow a : flows) for (Exit x : a.exits) if (x.kind().equals("EVENT") && !String.valueOf(x.target()).contains(Secrets.MASK)) for (Flow b : flows)
            if ((b.kind.equals("EVENT") || b.kind.equals("MESSAGE")) && Arrays.asList(b.trigger.split(", ")).contains(x.target())) a.triggers.add(b.id);
    }

    /**
     * A flow's id depends only on what it is, never on its position, so saved links survive when other code is added.
     * Parameters are left out unless two flows would otherwise be the same.
     */
    private void keys() {
        Map<String, List<Flow>> same = flows.stream().collect(Collectors.groupingBy(f -> f.kind + "|" + f.trigger + "|" + f.entry.replaceAll("\\(.*", "")));
        Set<String> seen = new HashSet<>();
        same.forEach((k, l) -> { for (Flow f : l) {
            f.id = Extractor.sha(l.size() == 1 ? k : f.kind + "|" + f.trigger + "|" + f.entry).substring(0, 10);
            if (!seen.add(f.id)) throw new IllegalStateException("Two flows share the id " + f.id + ": " + f.trigger + " " + f.entry);
        } });
    }

    private final Set<String> made = new HashSet<>();      // types built by a @Bean method or pulled in with @Import
    private void beans() {
        Set<String> stereo = new HashSet<>(rules.set("bean"));
        for (boolean more = true; more; ) {                                                        // project annotations built on @Component etc.
            more = false;
            for (Type t : p.types.values()) if (t.kind.equals("ANNOTATION_TYPE") && t.ann(stereo) != null) more |= stereo.add(t.simple);
        }
        for (Type t : p.types.values()) {
            if (!t.bean && !t.isAbstract && t.ann(stereo) != null) t.bean = true;
            for (Ann a : t.anns) if (a.name().equals("Import")) for (String v : a.all("value")) made.add(Extractor.simple(v.replace(".class", "")));
        }
        for (Method m : p.methods.values()) if (m.ann(Set.of("Bean")) != null) {
            made.add(Extractor.simple(m.returns));
            for (String c : m.creates) made.add(p.types.get(c).simple);
        }
    }
    /** True when Spring creates this class, or a subclass of it. Commented-out @Component means false. */
    private boolean wired(Type t) {
        return t.bean || made.contains(t.simple) || t.supers.stream().anyMatch(s -> made.contains(s) && !t.isAbstract)
                || p.types.values().stream().anyMatch(s -> s.supers.contains(t.simple) && (s.bean || made.contains(s.simple)));
    }

    private void edge(String from, String to, String type, Sure s, String why, int line) {
        Edge e = new Edge(from, to, type, s, why, line); edges.add(e);
        out.computeIfAbsent(from, k -> new ArrayList<>()).add(e);
    }
    private void link(Method m, Call c) {
        if (c.sure() == Sure.UNRESOLVED) { gaps.computeIfAbsent(m.id, k -> new ArrayList<>()).add(m.file + ":" + c.line() + " " + c.to().substring(2));
            edge(m.id, c.to(), "CALLS", Sure.UNRESOLVED, c.why(), c.line()); return; }
        Exit x = exit(m, c);
        if (x != null) { exits.computeIfAbsent(m.id, k -> new ArrayList<>()).add(x); edge(m.id, c.to(), x.kind() + "_" + x.op(), c.sure(), c.why(), c.line()); return; }
        Method target = p.methods.get(c.to());
        if (target == null) { edge(m.id, c.to(), "CALLS_LIBRARY", c.sure(), c.why(), c.line()); return; }

        List<Impl> impls = p.impls.getOrDefault(c.to(), List.of());
        if (c.receiver() != null && p.types.containsKey(c.receiver()) && !impls.isEmpty()) {       // only types that fit the receiver
            String r = p.types.get(c.receiver()).simple;
            impls = impls.stream().filter(i -> i.type().equals(c.receiver()) || p.types.get(i.type()).supers.contains(r)).toList();
        }
        if (!target.isAbstract) edge(m.id, c.to(), "CALLS", c.sure(), c.why(), c.line());
        if (impls.isEmpty()) {
            if (target.isAbstract && p.types.get(target.type).mapstruct) edge(m.id, c.to(), "CALLS", Sure.CERTAIN, "MapStruct generates this mapping", c.line());
            else if (target.isAbstract) { edge(m.id, c.to(), "CALLS", Sure.UNRESOLVED, "no implementation found", c.line());
                gaps.computeIfAbsent(m.id, k -> new ArrayList<>()).add(m.file + ":" + c.line() + " " + target.label() + " has no implementation in this repo"); }
            return;
        }
        // Virtual calls on concrete classes: the declared body plus possible overrides
        if (!target.isAbstract) { for (Impl i : impls) if (!i.method().equals(c.to())) edge(m.id, i.method(), "CALLS", Sure.POSSIBLE, "override in " + i.type(), c.line()); return; }
        String why; List<Impl> pick = impls;
        List<Impl> beans = impls.stream().filter(i -> p.types.get(i.type()).bean).toList();
        if (c.via() != null && !beans.isEmpty()) pick = beans;
        List<Impl> all = pick;
        if (distinct(pick) == 1) why = "only implementation";
        else {
            String q = c.qualifier();
            List<Impl> byQ = q == null ? List.of() : all.stream().filter(i -> p.types.get(i.type()).beanName.equals(q)).toList();
            List<Impl> prim = all.stream().filter(i -> p.types.get(i.type()).primary).toList();
            List<Impl> byName = all.stream().filter(i -> p.types.get(i.type()).beanName.equals(c.via())).toList();
            if (q != null && distinct(byQ) == 1) { pick = byQ; why = "@Qualifier(" + q + ")"; }
            else if (q == null && distinct(prim) == 1) { pick = prim; why = "@Primary"; }
            else if (q == null && distinct(byName) == 1) { pick = byName; why = "field name matches bean name"; }
            else why = distinct(all) + " implementations";
        }
        Sure s = c.sure().and(distinct(pick) == 1 ? Sure.CERTAIN : Sure.POSSIBLE);
        Set<String> done = new HashSet<>();
        for (Impl i : pick) if (done.add(i.method())) edge(m.id, i.method(), "CALLS", s, why, c.line());
    }
    private static long distinct(List<Impl> l) { return l.stream().map(Impl::method).distinct().count(); }

    private Exit exit(Method m, Call c) {
        Type r = c.receiver() == null ? null : p.types.get(c.receiver());
        Type o = c.owner() == null ? null : p.types.get(c.owner());
        String rs = r != null ? r.simple : c.receiver();
        Method target = p.methods.get(c.to());
        boolean hasBody = target != null && !target.isAbstract;
        for (Type t : Arrays.asList(r, o)) if (t != null && !hasBody) {
            if (t.kind.equals("INTERFACE")) {                                                    // MyBatis: XML statement or SQL annotation
                String op = p.sql.get(t.id + "#" + c.name());
                if (op == null && target != null && target.ann(Set.of("Select", "SelectProvider")) != null) op = "READ";
                if (op == null && target != null && target.ann(Set.of("Insert", "Update", "Delete", "InsertProvider", "UpdateProvider", "DeleteProvider")) != null) op = "WRITE";
                if (op != null) return new Exit("DB", op, t.simple + "." + c.name(), m.id, c.line(), c.sure());
            }
            if (t.kind.equals("INTERFACE") && t.supers.stream().anyMatch(s -> rules.set("exit.db.supertypes").contains(s) && p.types.values().stream().noneMatch(x -> x.simple.equals(s)))) {
                boolean write = rules.isWrite(c.name()) || target != null && target.ann(Set.of("Modifying")) != null;
                return new Exit("DB", write ? "WRITE" : "READ", table(t), m.id, c.line(), c.sure());
            }
            if (t.ann(rules.set("exit.http.annotations")) != null) return new Exit("HTTP", "CALL", t.simple + "." + c.name(), m.id, c.line(), c.sure());
        }
        if (rs == null || target != null) return null;
        if (rules.matchesCall("exit.db.calls", rs, c.name())) return new Exit("DB", rules.isWrite(c.name()) ? "WRITE" : "READ", rs + ": " + c.arg0(), m.id, c.line(), c.sure());
        if (rules.matchesCall("exit.event.calls", rs, c.name())) return new Exit("EVENT", "PUBLISH", c.arg0(), m.id, c.line(), c.sure());
        if (rules.matchesCall("exit.http.calls", rs, c.name())) return new Exit("HTTP", "CALL", rs + "." + c.name() + " " + c.arg0(), m.id, c.line(), c.sure());
        if (rules.matchesCall("exit.cache.calls", rs, c.name())) return new Exit("CACHE", c.name().toUpperCase(), String.valueOf(c.arg0()), m.id, c.line(), c.sure());
        if (rules.matchesCall("exit.storage.calls", rs, c.name())) return new Exit("STORAGE", c.name(), rs, m.id, c.line(), c.sure());
        if (rules.matchesCall("exit.process.calls", rs, c.name())) return new Exit("PROCESS", "START", c.arg0(), m.id, c.line(), c.sure());
        return null;
    }
    private String table(Type repo) {
        String e = repo.entity;
        if (e == null) for (Type t : p.types.values()) if (repo.supers.contains(t.simple) && t.entity != null) e = t.entity;
        if (e == null) return repo.simple;
        for (Type t : p.types.values()) if (t.simple.equals(e) && t.table != null) return t.table;
        return e;
    }

    /** An object handed to a library (validator, comparator, runnable) is called back by it. */
    private void callbacks(Method m) {
        for (String t : new LinkedHashSet<>(m.creates)) for (Method cb : p.methods.values())
            if (cb.type.equals(t) && cb.callback) edge(m.id, cb.id, "CALLBACK", Sure.POSSIBLE, "created here, called back by a library", m.start);
    }
    private void beforeHandlers() {
        for (Method h : p.methods.values()) if (h.ann(rules.set("entry.http")) != null) for (Method b : p.methods.values()) if (b.type.equals(h.type) && b != h) {
            if (b.ann(rules.set("before.always")) != null && b.ann(rules.set("entry.http")) == null) edge(h.id, b.id, "RUNS_BEFORE", Sure.CERTAIN, "@ModelAttribute", b.start);
            else if (b.ann(rules.set("before.maybe")) != null) edge(h.id, b.id, "RUNS_BEFORE", Sure.POSSIBLE, "@InitBinder", b.start);
        }
    }

    private void entries(Method m) {
        Type t = p.types.get(m.type);
        if (m.isAbstract) return;
        Method decl = m; Type declType = t;
        if (m.ann(rules.set("entry.http")) == null) for (var e : p.impls.entrySet())               // mapping declared on an interface
            if (e.getValue().stream().anyMatch(i -> i.method().equals(m.id)) && p.methods.get(e.getKey()) != null && p.methods.get(e.getKey()).ann(rules.set("entry.http")) != null) {
                decl = p.methods.get(e.getKey()); declType = p.types.get(decl.type); }
        Ann a = decl.ann(rules.set("entry.http"));
        if (a != null) {
            if (t.ann(Set.of("FeignClient")) != null) return;
            Ann base = declType.ann(Set.of("RequestMapping")); if (base == null) base = t.ann(Set.of("RequestMapping"));
            List<String> roots = base == null || base.all("value", "path").isEmpty() ? List.of("") : base.all("value", "path");
            List<String> paths = a.all("value", "path").isEmpty() ? List.of("") : a.all("value", "path");
            List<String> verbs = a.name().equals("RequestMapping") ? (a.all("method").isEmpty() ? List.of("ANY") : a.all("method").stream().map(Extractor::simple).toList())
                    : List.of(a.name().matches("(Get|Post|Put|Delete|Patch)Mapping") ? a.name().replace("Mapping", "").toUpperCase() : "ANY");
            for (String v : verbs) for (String r : roots) for (String s : paths) add("HTTP", v + " " + join(r, s), m);
        }
        if ((a = m.ann(rules.set("entry.message"))) != null) add("MESSAGE", String.join(", ", a.all("topics", "queues", "destination", "value", "topicPattern")), m);
        else if (m.ann(rules.set("entry.message.handler")) != null && (a = t.ann(rules.set("entry.message"))) != null) add("MESSAGE", String.join(", ", a.all("topics", "queues", "value")), m);
        if ((a = m.ann(rules.set("entry.schedule"))) != null) add("SCHEDULE", a.args().toString(), m);
        if ((a = m.ann(rules.set("entry.event"))) != null) add("EVENT", m.paramTypes.isEmpty() ? String.join(", ", a.all("value", "classes")).replace(".class", "") : m.paramTypes.get(0), m);
        if ((a = m.ann(rules.set("entry.error"))) != null) add("ERROR", m.paramTypes.isEmpty() ? a.all("value").toString() : m.paramTypes.get(0), m);
        if ((a = m.ann(rules.set("entry.startup"))) != null) add("STARTUP", a.name() + " " + m.name, m);
        if (m.isMain) add("MAIN", t.simple, m);
        if (m.callback && t.bean) add("CALLBACK", t.simple + "." + m.name, m);
    }
    private static String join(String a, String b) {
        String s = ("/" + a + "/" + b).replaceAll("/+", "/"); return s.length() > 1 && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
    private void add(String kind, String trigger, Method m) {
        if (!kind.equals("MAIN") && !wired(p.types.get(m.type))) { p.notWired.put(m.id, kind + " " + trigger); return; }
        Flow f = new Flow(); f.kind = kind; f.trigger = trigger; f.entry = m.id; flows.add(f);
    }

    private static boolean isExit(String type) { return type.indexOf('_') > 0 && !type.equals("RUNS_BEFORE") && !type.equals("CALLS_LIBRARY"); }

    /** Breadth-first, so each method keeps its shortest path; certain paths win over possible ones. */
    private void trace(Flow f) {
        Map<String, Step> best = new LinkedHashMap<>();
        for (Sure pass : List.of(Sure.CERTAIN, Sure.POSSIBLE)) {
            Deque<Step> q = new ArrayDeque<>();
            if (pass == Sure.CERTAIN) { Step s = new Step(f.entry, 0, Sure.CERTAIN, "entry", true); best.put(f.entry, s); q.add(s); } else q.addAll(best.values());
            while (!q.isEmpty()) {
                Step s = q.poll();
                for (Edge e : out.getOrDefault(s.method(), List.of())) {
                    if (!p.methods.containsKey(e.to()) || e.sure().compareTo(pass) > 0 || best.containsKey(e.to()) || isExit(e.type())) continue;
                    Step n = new Step(e.to(), s.depth() + 1, s.sure().and(e.sure()), e.type() + ": " + e.why(),
                            s.core() && !(e.sure() != Sure.CERTAIN && (e.type().equals("CALLBACK") || e.type().equals("RUNS_BEFORE")))); best.put(e.to(), n); q.add(n);
                }
            }
        }
        f.steps.addAll(best.values());
        for (Step s : f.steps) {
            usedBy.computeIfAbsent(s.method(), k -> new TreeSet<>()).add(f.id);
            for (Exit x : exits.getOrDefault(s.method(), List.of())) {
                Exit y = new Exit(x.kind(), x.op(), x.target(), x.method(), x.line(), x.sure().and(s.sure())); f.exits.add(y);
                if (s.core()) f.sure = f.sure.and(y.sure());
            }
            f.gaps.addAll(gaps.getOrDefault(s.method(), List.of()));
            if (s.core()) f.sure = f.sure.and(s.sure());
        }
        if (!f.gaps.isEmpty()) f.sure = Sure.UNRESOLVED;
    }

    /** Why a method is in no flow. Anything UNEXPLAINED is dead code or something the rules missed. */
    String unreachedReason(Method m) {
        Type t = p.types.get(m.type);
        if (m.init || m.ctor) return "CONSTRUCTOR";
        if (p.notWired.containsKey(m.id)) return "NOT_WIRED";
        if (m.accessor) return "ACCESSOR";
        if (Set.of("toString", "equals", "hashCode").contains(m.name)) return "OBJECT_METHOD";
        if (m.isAbstract) return "DECLARATION";
        if (m.callback) return "LIBRARY_CALLBACK";
        if (m.paramTypes.isEmpty() && m.name.matches("(get|is)[A-Z].*")) return "PROPERTY_GETTER";   // templates and JSON call these by name
        return "UNEXPLAINED";
    }
    Map<String, List<Method>> unreached() {
        return p.methods.values().stream().filter(m -> !usedBy.containsKey(m.id)).collect(Collectors.groupingBy(this::unreachedReason, TreeMap::new, Collectors.toList()));
    }
}
