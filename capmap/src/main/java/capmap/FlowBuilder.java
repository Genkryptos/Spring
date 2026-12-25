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
        Set<String> called = new HashSet<>(); for (Edge e : edges) called.add(e.to());
        for (Method m : p.methods.values()) { m.unseen &= !called.contains(m.id); if (m.unseen || hook(m)) m.callback = true; }
        for (Method m : p.methods.values()) callbacks(m);
        beforeHandlers();
        for (Method m : p.methods.values()) entries(m);
        handlers();
        long hidden = flows.stream().filter(f -> f.kind.equals("CALLBACK") && p.types.get(p.methods.get(f.entry).type).ann(Set.of("RestController", "Controller")) != null).count();
        if (hidden > 0) p.warnings.add(hidden + " controller methods implement an interface that is not in the source, probably generated from OpenAPI or in a library, so their URLs are unknown. "
                + "If the project generates it, generate it first (target/generated-sources), then index again.");
        flows.sort(Comparator.comparing((Flow f) -> f.kind).thenComparing(f -> f.trigger).thenComparing(f -> f.entry));
        keys(); for (Flow f : flows) trace(f);
        parts(); outside();
        Map<String, String> byEntry = new HashMap<>(); for (Flow f : flows) if (f.kind.equals("HANDLER")) byEntry.put(f.trigger.replaceAll(" by .*", "") + f.entry, f.id);
        for (Flow a : flows) a.many.forEach((call, to) -> { for (String t : to) a.triggers.add(byEntry.get(call.replaceAll(" at .*", "") + t)); });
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
        Set<String> stereo = rules.set("bean");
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
        if (own != null) ownOf.put(e, own); if (keeps) keep.add(e); else if (self != null) selfOf.put(e, self);
        out.computeIfAbsent(from, k -> new ArrayList<>()).add(e);
    }
    // Which class an object really has, so that code in a shared parent class leads only to that class's own methods
    private record Own(String declared, int line, Sure sure) {}
    private final Map<Edge, Own> ownOf = new IdentityHashMap<>(); private final Map<String, List<Own>> owns = new HashMap<>();
    private final Set<Edge> keep = Collections.newSetFromMap(new IdentityHashMap<>()); private final Map<Edge, String> selfOf = new IdentityHashMap<>();
    private Own own; private boolean keeps; private String self; private Set<String> parents;
    private String exact(String type) {
        if (parents == null) { parents = new HashSet<>(); for (Type t : p.types.values()) parents.addAll(t.supers); }
        Type t = type == null ? null : p.types.get(type); return t == null || t.isAbstract || parents.contains(t.simple) ? null : type;
    }
    /** The method that runs when an object of this class calls the declared method on itself, or null if that is not known. */
    private String runs(String declared, String self) {
        if (self == null) return null; Method d = p.methods.get(declared); Type owner = p.types.get(d.type);
        if (!self.equals(d.type) && !p.types.get(self).supers.contains(owner.simple)) return null;
        for (Impl i : p.impls.getOrDefault(declared, List.of())) if (i.type().equals(self)) return i.method();
        return d.isAbstract ? null : declared;
    }
    private void link(Method m, Call c) {
        own = null; self = null; keeps = c.on() != null;
        try { follow(m, c); } finally { own = null; self = null; keeps = false; }
    }
    private void follow(Method m, Call c) {
        if (c.sure() == Sure.UNRESOLVED) { gaps.computeIfAbsent(m.id, k -> new ArrayList<>()).add(m.file + ":" + c.line() + " " + c.to().substring(2));
            edge(m.id, c.to(), "CALLS", Sure.UNRESOLVED, c.why(), c.line()); return; }
        Exit x = exit(m, c);
        if (x != null) { exits.computeIfAbsent(m.id, k -> new ArrayList<>()).add(x); edge(m.id, c.to(), x.kind() + "_" + x.op(), c.sure(), c.why(), c.line()); fragment(m, c); return; }
        Method target = p.methods.get(c.to());
        if (target != null && p.types.get(target.type).proto) return;
        if (target == null) { edge(m.id, c.to(), "CALLS_LIBRARY", c.sure(), c.why(), c.line()); return; }

        List<Impl> impls = "super".equals(c.on()) ? List.of() : p.impls.getOrDefault(c.to(), List.of());
        if ("this".equals(c.on()) && !impls.isEmpty()) { own = new Own(c.to(), c.line(), c.sure()); owns.computeIfAbsent(m.id, k -> new ArrayList<>()).add(own); }
        if (c.receiver() != null && p.types.containsKey(c.receiver()) && !impls.isEmpty()) {       // only types that fit the receiver
            String r = p.types.get(c.receiver()).simple;
            impls = impls.stream().filter(i -> i.type().equals(c.receiver()) || p.types.get(i.type()).supers.contains(r)).toList();
        }
        self = exact(c.receiver()); if (!target.isAbstract) edge(m.id, c.to(), "CALLS", c.sure(), c.why(), c.line());
        if (impls.isEmpty()) {
            if (target.isAbstract && p.types.get(target.type).mapstruct) edge(m.id, c.to(), "CALLS", Sure.CERTAIN, "MapStruct generates this mapping", c.line());
            else if (target.isAbstract && p.lombokImpls.contains(c.to())) edge(m.id, c.to(), "CALLS", Sure.CERTAIN, "Lombok generates this getter or setter", c.line());
            else if (target.isAbstract && p.lambdaTypes.contains(target.type)) edge(m.id, c.to(), "CALLS", Sure.POSSIBLE, "implemented by a lambda; its code counts where it is written", c.line());
            else if (target.isAbstract && projection(target.type)) edge(m.id, c.to(), "CALLS", Sure.POSSIBLE, "an interface of getters only: the framework fills it with data", c.line());
            else if (target.isAbstract) { edge(m.id, c.to(), "CALLS", Sure.UNRESOLVED, "no implementation found", c.line());
                gaps.computeIfAbsent(m.id, k -> new ArrayList<>()).add(m.file + ":" + c.line() + " " + target.label() + " has no implementation in this repo"); }
            return;
        }
        // Virtual calls on concrete classes: the declared body plus possible overrides
        if (!target.isAbstract) {
            if (many(m, c, target, impls)) return;
            for (Impl i : impls) if (!i.method().equals(c.to())) { self = only(impls, i.method()); edge(m.id, i.method(), "CALLS", Sure.POSSIBLE, "override in " + i.type(), c.line()); }
            return;
        }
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
            else { if (many(m, c, target, all)) return; why = distinct(all) + " implementations"; }
        }
        Sure s = c.sure().and(distinct(pick) == 1 ? Sure.CERTAIN : Sure.POSSIBLE);
        Set<String> done = new HashSet<>();
        for (Impl i : pick) if (done.add(i.method())) { self = only(pick, i.method()); edge(m.id, i.method(), "CALLS", s, why, c.line()); }
    }
    private boolean springData(Type t) { return t.supers.stream().anyMatch(s -> rules.set("exit.db.supertypes").contains(s) && p.types.values().stream().noneMatch(x -> x.simple.equals(s))); }
    /** Spring Data runs a method that a repository inherits from an interface of the project in a class of the project, which it finds by name: TicketSearchImpl. */
    private void fragment(Method m, Call c) {
        Type repo = c.receiver() == null ? null : p.types.get(c.receiver()); Method target = p.methods.get(c.to());
        if (repo == null || target == null || !target.isAbstract || !springData(repo) || springData(p.types.get(target.type))) return;
        List<Impl> all = p.impls.getOrDefault(c.to(), List.of()).stream().filter(i -> !p.types.get(i.type()).supers.contains(repo.simple)).toList();     // not a stand-in for the whole repository
        Set<String> names = Set.of(p.types.get(target.type).simple + "Impl", repo.simple + "Impl");
        List<Impl> named = all.stream().filter(i -> names.contains(p.types.get(i.type()).simple)).toList(), pick = named.isEmpty() ? all : named;
        if (pick.isEmpty() || many(m, c, target, pick)) return;
        Sure s = c.sure().and(distinct(pick) == 1 && !named.isEmpty() ? Sure.CERTAIN : Sure.POSSIBLE); Set<String> done = new HashSet<>();
        for (Impl i : pick) if (done.add(i.method())) { self = only(pick, i.method()); edge(m.id, i.method(), "CALLS", s, "implements a method of the repository " + repo.simple, c.line()); }
    }
    private static String only(List<Impl> l, String method) { List<String> t = l.stream().filter(i -> i.method().equals(method)).map(Impl::type).distinct().toList(); return t.size() == 1 ? t.get(0) : null; }
    private final Map<String, Boolean> projections = new HashMap<>();
    private boolean projection(String type) {
        return projections.computeIfAbsent(type, t -> p.types.get(t).kind.equals("INTERFACE") && p.methods.values().stream().filter(m -> m.type.equals(t) && m.isAbstract).allMatch(m -> m.paramTypes.isEmpty() && m.name.matches("(get|is)[A-Z].*")));
    }
    /** A call with this many implementations says nothing about the flow it is in. Following all of them would put half of a large project into every flow. */
    private boolean many(Method m, Call c, Method target, List<Impl> all) {
        Set<String> to = new TreeSet<>(); for (Impl i : all) if (!i.method().equals(c.to())) to.add(i.method());
        if (to.size() <= rules.number("follow.max", 8)) return false;
        wide.computeIfAbsent(m.id, k -> new ArrayList<>()).add(new Wide(target.label(), m.file + ":" + c.line(), to, own));
        return true;
    }
    private record Wide(String call, String at, Set<String> to, Own own) {}
    private final Set<String> leftOut = new HashSet<>();
    private final Map<String, List<Wide>> wide = new LinkedHashMap<>();
    private final Map<String, Set<String>> handlers = new TreeMap<>();      // call, then the implementations that do something
    private final Set<String> behind = new HashSet<>();                     // only reached through such a call

    /** Each implementation that reads, writes or calls something, or has a rule of its own, is a flow of its own; the flows that may run it are linked to it, as with events. */
    private void handlers() {
        if (wide.isEmpty()) return;
        Deque<String> q = new ArrayDeque<>();
        for (List<Wide> l : wide.values()) for (Wide w : l) for (String t : w.to()) { if (behind.add(t)) q.add(t); if (works(t)) handlers.computeIfAbsent(w.call(), k -> new TreeSet<>()).add(t); }
        while (!q.isEmpty()) for (Edge e : out.getOrDefault(q.poll(), List.of())) if (p.methods.containsKey(e.to()) && behind.add(e.to())) q.add(e.to());
        handlers.forEach((call, to) -> { for (String t : to) { Flow f = new Flow(); f.kind = "HANDLER"; f.trigger = call + " by " + p.types.get(p.methods.get(t).type).simple; f.entry = t; flows.add(f); } });
    }
    private Set<String> works;
    /** It has a rule of its own, or reads, writes or calls something in the end. */
    private boolean works(String method) {
        if (works == null) {
            works = new HashSet<>(exits.keySet()); Deque<String> q = new ArrayDeque<>(works); Map<String, Set<String>> callers = new HashMap<>();
            for (Edge e : edges) if (!isExit(e.type())) callers.computeIfAbsent(e.to(), k -> new HashSet<>()).add(e.from());
            while (!q.isEmpty()) for (String c : callers.getOrDefault(q.poll(), Set.of())) if (works.add(c)) q.add(c);
        }
        return works.contains(method) || !p.methods.get(method).signals.isEmpty();
    }
    /** Code that is only at the far end of flows that were cut gets a flow of its own, starting where it is called, so that nothing is lost. */
    private void parts() {
        Map<String, String> ids = new TreeMap<>();
        for (Set<String> start = new TreeSet<>(); ; start.clear()) {
            for (String m : usedBy.keySet()) for (Edge e : out.getOrDefault(m, List.of())) if (leftOut.contains(e.to()) && !usedBy.containsKey(e.to()) && works(e.to())) start.add(e.to());
            if (start.isEmpty()) break;
            for (String m : start) if (!usedBy.containsKey(m)) {
                Flow f = new Flow(); f.kind = "PART"; f.trigger = p.methods.get(m).label(); f.entry = m; f.id = Extractor.sha("PART|" + m).substring(0, 10);
                flows.add(f); ids.put(m, f.id); trace(f);
            }
        }
        if (!ids.isEmpty()) for (Flow f : flows) for (Step s : f.steps) for (Edge e : out.getOrDefault(s.method(), List.of())) if (ids.containsKey(e.to()) && !ids.get(e.to()).equals(f.id)) f.triggers.add(ids.get(e.to()));
    }
    private static long distinct(List<Impl> l) { return l.stream().map(Impl::method).distinct().count(); }

    private Exit exit(Method m, Call c) {
        Type r = c.receiver() == null ? null : p.types.get(c.receiver());
        Type o = c.owner() == null ? null : p.types.get(c.owner());
        String rs = r != null ? r.simple : c.receiver();
        if (c.to().startsWith("lib:")) rs = c.to().substring(4, c.to().indexOf('#'));       // the receiver is a full name when the library is on the classpath; rules use the short one
        Method target = p.methods.get(c.to());
        boolean hasBody = target != null && !target.isAbstract;
        for (Type t : Arrays.asList(r, o)) if (t != null && !hasBody) {
            if (t.kind.equals("INTERFACE")) {                                                    // MyBatis: XML statement or SQL annotation
                String op = p.sql.get(t.id + "#" + c.name());
                if (op == null && target != null && target.ann(Set.of("Select", "SelectProvider")) != null) op = "READ";
                if (op == null && target != null && target.ann(Set.of("Insert", "Update", "Delete", "InsertProvider", "UpdateProvider", "DeleteProvider")) != null) op = "WRITE";
                if (op != null) return new Exit("DB", op, t.simple + "." + c.name(), m.id, c.line(), c.sure());
            }
            if (t.kind.equals("INTERFACE") && springData(t)) {
                Ann query = target == null ? null : target.ann(Set.of("Query", "Procedure", "NativeQuery")); String sql = query == null ? "" : String.valueOf(query.first("value", "procedureName", "name")).strip();
                String function = query == null ? null : query.name().equals("Procedure") ? sql.equals("null") ? c.name() : sql : function(sql);
                if (function != null) return new Exit("DB", "CALL", function + "(), a database function that may also write", m.id, c.line(), c.sure());
                boolean write = sql.matches("(?is)(insert|update|delete|merge|with\\b.*\\b(insert\\s+into|update|delete\\s+from))\\b.*") || !sql.matches("(?is)(select|from|with)\\b.*") && rules.isWrite(c.name()) || target != null && target.ann(Set.of("Modifying")) != null;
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
    /** The function in "select close_month(:id)" or "select * from close_month(:id)", or null. What it does is in the database, so it may write. */
    private static String function(String sql) {
        var f = java.util.regex.Pattern.compile("(?is)^(?:select\\s+(?:\\*\\s+from\\s+)?|call\\s+|\\{\\s*call\\s+)([\\w.]+)\\s*\\(.*").matcher(sql);
        if (!f.matches() || !sql.matches("(?is)(call|\\{|select\\s+\\*).*") && sql.matches("(?is).*\\bfrom\\b.*")) return null;
        return Set.of("count", "sum", "max", "min", "avg", "coalesce", "distinct", "case", "cast", "new", "exists", "nextval", "now", "not", "concat", "lower", "upper").contains(f.group(1).toLowerCase(Locale.ROOT)) ? null : f.group(1);
    }
    private String table(Type repo) {
        String e = repo.entity;
        if (e == null) for (Type t : p.types.values()) if (repo.supers.contains(t.simple) && t.entity != null) e = t.entity;
        if (e == null) return repo.simple;
        for (Type t : p.types.values()) if (t.simple.equals(e) && t.table != null) return t.table;
        return e;
    }

    private Map<String, List<Method>> callbacks;
    /** An object handed to a library (validator, comparator, runnable) is called back by it. */
    private void callbacks(Method m) {
        if (callbacks == null) callbacks = p.methods.values().stream().filter(x -> x.callback).collect(Collectors.groupingBy(x -> x.type));
        for (String t : new LinkedHashSet<>(m.creates)) for (Method cb : callbacks.getOrDefault(t, List.of()))
            edge(m.id, cb.id, "CALLBACK", Sure.POSSIBLE, "created here, called back by a library", m.start);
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
        if (t.ann(Set.of("Aspect")) != null && (a = m.ann(rules.set("entry.aspect"))) != null) add("ASPECT", a.name() + " " + a.first("pointcut", "value"), m);
        if (m.isMain) add("MAIN", t.simple, m);
        if (m.callback && t.bean) add("CALLBACK", t.simple + "." + m.name, m);
    }
    private static String join(String a, String b) {
        String s = ("/" + a + "/" + b).replaceAll("/+", "/"); return s.length() > 1 && s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
    private void add(String kind, String trigger, Method m) {
        if (!kind.equals("MAIN") && !wired(p.types.get(m.type))) { p.notWired.put(m.id, kind + " " + trigger); return; }
        if (flows.stream().anyMatch(o -> o.kind.equals(kind) && o.trigger.equals(trigger) && o.entry.equals(m.id))) return;       // paths such as {"", "/"} are the same trigger
        Flow f = new Flow(); f.kind = kind; f.trigger = trigger; f.entry = m.id; if (kind.equals("CALLBACK") && m.unseen) f.sure = Sure.POSSIBLE; flows.add(f);
    }
    private boolean hook(Method m) { return m.ann(rules.set("callback.annotations")) != null; }
    private final Set<String> outside = new HashSet<>();
    /** Code that runs, but not as part of a flow: what a constructor, a constant or a static block calls, what a library then calls on the object made there, and hooks such as @PrePersist. */
    private void outside() {
        Map<String, List<String>> setup = new HashMap<>(); for (Method m : p.methods.values()) if (m.init || m.ctor) setup.computeIfAbsent(m.type, k -> new ArrayList<>()).add(m.id);
        Set<String> live = new HashSet<>(), types = new HashSet<>(); Deque<String> q = new ArrayDeque<>();
        for (String m : usedBy.keySet()) if (live.add(m)) q.add(m);
        for (Method m : p.methods.values()) if (hook(m) && live.add(m.id)) q.add(m.id);
        for (Type t : p.types.values()) if (!t.isAbstract && wired(t) && types.add(t.id)) for (String s : setup.getOrDefault(t.id, List.of())) if (live.add(s)) q.add(s);
        while (!q.isEmpty()) {
            Method m = p.methods.get(q.poll()); if (!usedBy.containsKey(m.id)) outside.add(m.id);
            Set<String> use = new HashSet<>(m.touches); use.add(m.type);
            for (String t : use) if (types.add(t)) for (String s : setup.getOrDefault(t, List.of())) if (p.methods.get(s).init && live.add(s)) q.add(s);
            for (Edge e : out.getOrDefault(m.id, List.of())) if (p.methods.containsKey(e.to()) && !isExit(e.type()) && live.add(e.to())) q.add(e.to());
        }
    }

    private static boolean isExit(String type) { return type.indexOf('_') > 0 && !type.equals("RUNS_BEFORE") && !type.equals("CALLS_LIBRARY"); }

    /** Getters, constructors and field values: too many to count, and nothing to read in them. */
    private boolean plain(String id) { Method m = p.methods.get(id); return m.accessor || m.init || m.ctor && m.signals.isEmpty(); }

    /** Breadth-first, so each method keeps its shortest path; certain paths win over possible ones. A method in a shared parent class is followed once for each class it runs in. */
    private void trace(Flow f) {
        Map<String, Step> seen = new LinkedHashMap<>(), best = new LinkedHashMap<>();
        for (Sure pass : List.of(Sure.CERTAIN, Sure.POSSIBLE)) {
            Deque<Step> q = new ArrayDeque<>();
            if (pass == Sure.CERTAIN) visit(new Step(f.entry, 0, Sure.CERTAIN, "entry", true, exact(p.methods.get(f.entry).type)), seen, best, q); else q.addAll(seen.values());
            while (!q.isEmpty()) {
                Step s = q.poll();
                for (Own o : owns.getOrDefault(s.method(), List.of())) { String to = runs(o.declared(), s.self());
                    if (to != null && o.sure().compareTo(pass) <= 0) visit(new Step(to, s.depth() + 1, s.sure().and(o.sure()), "CALLS: resolved", s.core(), s.self()), seen, best, q); }
                for (Edge e : out.getOrDefault(s.method(), List.of())) {
                    if (!p.methods.containsKey(e.to()) || e.sure().compareTo(pass) > 0 || isExit(e.type()) || ownOf.containsKey(e) && runs(ownOf.get(e).declared(), s.self()) != null) continue;
                    visit(new Step(e.to(), s.depth() + 1, s.sure().and(e.sure()), e.type() + ": " + e.why(),
                            s.core() && !(e.sure() != Sure.CERTAIN && (e.type().equals("CALLBACK") || e.type().equals("RUNS_BEFORE"))), keep.contains(e) ? s.self() : selfOf.get(e)), seen, best, q);
                }
            }
        }
        f.steps.addAll(best.values());
        int max = rules.number("flow.max.steps", 600);
        if (f.steps.stream().filter(s -> !plain(s.method())).count() > max) {                                    // in a large system everything leads to everything: keep what is near and certain, and say so
            f.steps.sort(Comparator.comparingInt((Step s) -> s.depth() + (s.sure() == Sure.CERTAIN ? 0 : 3) + (exits.containsKey(s.method()) || !p.methods.get(s.method()).signals.isEmpty() ? 0 : 1)));
            int end = 0; for (int n = 0; n < max; end++) if (!plain(f.steps.get(end).method())) n++;
            List<Step> rest = f.steps.subList(end, f.steps.size()); rest.forEach(s -> { best.remove(s.method()); f.cut.add(s.method()); leftOut.add(s.method()); }); rest.clear();
            f.steps.sort(Comparator.comparing(Step::sure).thenComparingInt(Step::depth)); f.sure = Sure.POSSIBLE;
        }
        for (Step s : f.steps) {
            usedBy.computeIfAbsent(s.method(), k -> new TreeSet<>()).add(f.id);
            for (Exit x : exits.getOrDefault(s.method(), List.of())) {
                Exit y = new Exit(x.kind(), x.op(), x.target(), x.method(), x.line(), x.sure().and(s.sure())); f.exits.add(y);
                if (s.core()) f.sure = f.sure.and(y.sure());
            }
            f.gaps.addAll(gaps.getOrDefault(s.method(), List.of()));
            if (s.core()) f.sure = f.sure.and(s.sure());
        }
        for (Step s : seen.values()) if (best.containsKey(s.method())) for (Wide w : wide.getOrDefault(s.method(), List.of())) {
            if (w.own() != null && runs(w.own().declared(), s.self()) != null) continue;
            Set<String> to = new TreeSet<>(w.to()); to.retainAll(handlers.getOrDefault(w.call(), Set.of()));
            if (!to.isEmpty()) { f.many.put(w.call() + " at " + w.at(), to); f.sure = f.sure.and(Sure.POSSIBLE); }
        }
        if (!f.gaps.isEmpty()) f.sure = Sure.UNRESOLVED;
    }
    private void visit(Step n, Map<String, Step> seen, Map<String, Step> best, Deque<Step> q) {
        String self = n.self() != null && (n.self().equals(p.methods.get(n.method()).type) || p.types.get(n.self()).supers.contains(p.types.get(p.methods.get(n.method()).type).simple)) ? n.self() : null;
        Step s = new Step(n.method(), n.depth(), n.sure(), n.via(), n.core(), self);
        if (seen.putIfAbsent(s.method() + "|" + self, s) == null) { best.putIfAbsent(s.method(), s); q.add(s); }
    }

    /** Why a method is in no flow. Anything UNEXPLAINED is dead code or something the rules missed. */
    String unreachedReason(Method m) {
        Type t = p.types.get(m.type);
        if (t.proto) return "GENERATED";
        if (m.init || m.ctor) return "CONSTRUCTOR";
        if (p.notWired.containsKey(m.id)) return "NOT_WIRED";
        if (m.accessor) return "ACCESSOR";
        if (Set.of("toString", "equals", "hashCode").contains(m.name)) return "OBJECT_METHOD";
        if (m.isAbstract) return "DECLARATION";
        if (m.callback) return "LIBRARY_CALLBACK";
        if (leftOut.contains(m.id)) return "TOO_FAR";                                                // only at the far end of flows that are too large
        if (behind.contains(m.id)) return "ONE_OF_MANY";                                          // reached only through a call with many implementations
        if (outside.contains(m.id)) return "OUTSIDE_FLOWS";
        if (m.paramTypes.isEmpty() && m.name.matches("(get|is)[A-Z].*")) return "PROPERTY_GETTER";   // templates and JSON call these by name
        return "UNEXPLAINED";
    }
    Map<String, List<Method>> unreached() {
        return p.methods.values().stream().filter(m -> !usedBy.containsKey(m.id)).collect(Collectors.groupingBy(this::unreachedReason, TreeMap::new, Collectors.toList()));
    }
}
