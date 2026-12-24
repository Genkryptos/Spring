package capmap;

import capmap.Model.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.stream.*;

public final class Main {
    private static final String USAGE = """
        capmap - map what a Java codebase does, from entry point to exit

          capmap index <repo> [--classpath CP|@file] [--rules file] [--out dir]
          capmap flows              list every flow
          capmap flow <id>          one flow with steps, rules and exits
          capmap search <words>     find code and the flows that use it
          capmap save <file|folder> check capability JSON and load it; a folder replaces what is loaded
          capmap verify <file>      compare endpoints with a running app's /actuator/mappings JSON

        --out defaults to ./capmap-out and holds graph.db, report.md and flows/*.json
        """;

    public static void main(String[] a) throws Exception {
        List<String> args = new ArrayList<>(); Map<String, String> opt = new HashMap<>();
        for (int i = 0; i < a.length; i++) if (a[i].startsWith("--")) { if (i + 1 >= a.length) fail("Missing value for " + a[i]); opt.put(a[i].substring(2), a[++i]); } else args.add(a[i]);
        for (String o : opt.keySet()) if (!Set.of("classpath", "source-path", "rules", "out").contains(o)) fail("Unknown option --" + o);
        if (args.isEmpty()) { System.out.print(USAGE); return; }
        Path out = Path.of(opt.getOrDefault("out", "capmap-out"));
        String cmd = args.get(0);
        if (cmd.equals("index")) { need(args, 2); index(Path.of(args.get(1)), opt, out); return; }
        if (!Set.of("flows", "flow", "search", "verify", "save").contains(cmd)) fail("Unknown command: " + cmd);
        Path db = out.resolve("graph.db");
        if (!Files.exists(db)) fail("No index at " + db + ". Run: capmap index <repo>");
        try (Store s = new Store(db)) {
            if (s.outdated) fail("The index at " + db + " was made by an older capmap. Run: capmap index <repo>");
            switch (cmd) {
                case "flows" -> { try (Statement q = s.db.createStatement(); ResultSet r = q.executeQuery("select f.id,kind,trigger,confidence,(select group_concat(distinct kind||' '||op||' '||target) from flow_exit x where x.flow_id=f.id) from flow f order by kind, trigger, entry_id")) {
                    while (r.next()) System.out.printf("%s  %-9s %-45s %-10s %s%n", r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5) == null ? "-" : r.getString(5)); } }
                case "flow" -> { need(args, 2); if (!args.get(1).matches("[0-9a-f]{4,10}")) fail("Use the id from capmap flows, at least its first 4 characters."); try (Stream<Path> f = Files.list(out.resolve("flows"))) {
                    List<Path> hit = f.filter(x -> x.getFileName().toString().matches(".*-" + args.get(1) + "[0-9a-f]*\\.json")).toList();
                    if (hit.isEmpty()) fail("No flow " + args.get(1)); if (hit.size() > 1) fail("More than one flow starts with " + args.get(1));
                    System.out.print(Files.readString(hit.get(0))); } }
                case "search" -> { need(args, 2); var hits = s.search(String.join(" ", args.subList(1, args.size()))); System.out.println(hits.isEmpty() ? "Nothing found." : String.join("\n", hits)); }
                case "save" -> { need(args, 2); Path f = Path.of(args.get(1)); if (!Files.exists(f)) fail("No such file or folder: " + f);
                    boolean ok = false; try { ok = new Capabilities(s.db).save(f); } catch (IllegalArgumentException e) { fail(e.getMessage()); }
                    if (!ok) System.exit(1); }
                case "verify" -> { need(args, 2); verify(s, Path.of(args.get(1))); }
            }
        }
    }
    /** Turns "libs/*" into the jars inside it; the compiler API does not do this for us. */
    private static String expand(String cp) throws Exception {
        List<String> out = new ArrayList<>();
        for (String e : cp.split(java.io.File.pathSeparator)) {
            if (!e.endsWith("*")) { out.add(e); continue; }
            Path dir = Path.of(e.substring(0, e.length() - 1));
            if (!Files.isDirectory(dir)) fail("Classpath folder not found: " + dir);
            try (Stream<Path> s = Files.list(dir)) { s.map(Path::toString).filter(x -> x.endsWith(".jar")).sorted().forEach(out::add); }
        }
        return String.join(java.io.File.pathSeparator, out);
    }
    private static void need(List<String> a, int n) { if (a.size() < n) fail("Missing argument.\n\n" + USAGE); }
    private static void fail(String m) { System.err.println(m); System.exit(2); }

    private static void index(Path repo, Map<String, String> opt, Path out) throws Exception {
        if (!Files.isDirectory(repo)) fail("Not a folder: " + repo);
        String cp = opt.get("classpath");
        if (cp != null && cp.startsWith("@")) cp = Files.readString(Path.of(cp.substring(1))).trim();
        if (cp != null) cp = expand(cp);
        long t0 = System.currentTimeMillis();
        Rules rules = Rules.load(opt.containsKey("rules") ? Path.of(opt.get("rules")) : null);
        Project p = new Extractor(repo, rules).run(cp, opt.get("source-path"));
        FlowBuilder fb = new FlowBuilder(p, rules); fb.run();
        Files.createDirectories(out);
        Map<String, List<String>> diff; List<String> stale; int loaded;
        try (Store s = new Store(out.resolve("graph.db"))) { diff = s.save(p, fb); Capabilities c = new Capabilities(s.db); stale = c.recheck(); loaded = c.loaded().size(); }
        Path dir = out.resolve("flows"); Files.createDirectories(dir);
        try (Stream<Path> old = Files.list(dir)) { for (Path f : old.filter(x -> x.getFileName().toString().matches("(\\d{3,}-.*|.*-[0-9a-f]{10})\\.json")).toList()) Files.delete(f); }
        for (Flow f : fb.flows) {
            String slug = (f.kind + "-" + f.trigger).toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
            Files.writeString(dir.resolve(slug.substring(0, Math.min(60, slug.length())) + "-" + f.id + ".json"), Json.write(Report.flow(f, p, fb)));
        }
        String report = Report.markdown(p, fb, diff, stale);
        Files.writeString(out.resolve("report.md"), report);
        System.out.print(Report.summary(p, fb, diff));
        if (loaded > 0) System.out.printf("Capabilities: %d loaded, %d STALE%n", loaded, stale.stream().map(x -> x.substring(0, x.indexOf(':'))).distinct().count());
        stale.forEach(x -> System.out.println("  STALE  " + x));
        System.out.printf("%nWrote %s (%.1fs)%n", out, (System.currentTimeMillis() - t0) / 1000.0);
    }

    /** The running app is the truth: any endpoint it has that we lack is a miss. */
    private static void verify(Store s, Path file) throws Exception {
        Set<String> real = new TreeSet<>(), mine = new TreeSet<>(); collect(Json.read(Files.readString(file)), real);
        if (real.isEmpty()) fail("No request mappings found in " + file);
        try (Statement q = s.db.createStatement(); ResultSet r = q.executeQuery("select trigger from flow where kind='HTTP'")) { while (r.next()) mine.add(r.getString(1)); }
        Set<String> missed = new TreeSet<>(real); missed.removeAll(mine); Set<String> extra = new TreeSet<>(mine); extra.removeAll(real);
        System.out.printf("Running app: %d endpoints. Found by capmap: %d.%n", real.size(), real.size() - missed.size());
        missed.forEach(x -> System.out.println("  MISSED  " + x)); extra.forEach(x -> System.out.println("  NOT IN APP  " + x + "  (profile, condition or stale build?)"));
        if (!missed.isEmpty()) System.exit(1);
    }
    @SuppressWarnings("unchecked")
    private static void collect(Object o, Set<String> out) {
        if (o instanceof List<?> l) l.forEach(x -> collect(x, out));
        else if (o instanceof Map<?, ?> m) {
            if (m.get("requestMappingConditions") instanceof Map<?, ?> c) {
                String handler = String.valueOf(((Map<String, Object>) m).get("handlerMethod"));
                if (handler.contains("org.springframework.boot.") || handler.contains("springdoc")) return;
                List<String> verbs = (List<String>) c.get("methods"), pats = (List<String>) c.get("patterns");
                if (pats != null) for (String v : verbs == null || verbs.isEmpty() ? List.of("ANY") : verbs) for (String x : pats) out.add(v + " " + (x.isEmpty() ? "/" : x));
            } else m.values().forEach(x -> collect(x, out));
        }
    }
}
