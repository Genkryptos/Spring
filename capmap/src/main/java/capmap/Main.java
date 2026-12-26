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
          capmap delta <folder>     what changed since the capabilities in this folder were accepted
          capmap baseline <folder>  accept them: record the code as it is now
          capmap story <file>       check a story file before it is used, and write it in the one structure capmap reads
          capmap match <story>      optional: suggest flows and capabilities for each acceptance criterion (JSON, already split)
          capmap report <file> [story]  record the verdicts for a story, check their quotes and write the report
          capmap verify <file>      compare endpoints with a running app's /actuator/mappings JSON

        --out defaults to ./capmap-out and holds graph.db, report.md and flows/*.json
        """;

    public static void main(String[] a) throws Exception {
        if (a.length > 0 && Set.of("--help", "-h", "help").contains(a[0])) { System.out.print(USAGE); return; }
        List<String> args = new ArrayList<>(); Map<String, String> opt = new HashMap<>();
        for (int i = 0; i < a.length; i++) if (a[i].startsWith("--")) { if (i + 1 >= a.length) fail("Missing value for " + a[i]); opt.put(a[i].substring(2), a[++i]); } else args.add(a[i]);
        for (String o : opt.keySet()) if (!Set.of("classpath", "source-path", "rules", "out").contains(o)) fail("Unknown option --" + o);
        if (args.isEmpty()) { System.out.print(USAGE); return; }
        Path out = Path.of(opt.getOrDefault("out", "capmap-out"));
        String cmd = args.get(0);
        if (cmd.equals("index")) { need(args, 2); index(Path.of(args.get(1)), opt, out); return; }
        if (cmd.equals("story")) { need(args, 2); story(Path.of(args.get(1))); return; }
        if (!Set.of("flows", "flow", "search", "verify", "save", "match", "report", "delta", "baseline").contains(cmd)) fail("Unknown command: " + cmd);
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
                    boolean ok = false; try { ok = new Capabilities(s.db).save(f, System.out); } catch (IllegalArgumentException e) { fail(e.getMessage()); }
                    if (!ok) System.exit(1); }
                case "delta", "baseline" -> { need(args, 2); Path f = Path.of(args.get(1)); if (!Files.isDirectory(f)) fail("Not a folder: " + f);
                    try { Delta d = new Delta(s.db, f); System.out.print(cmd.equals("delta") ? d.report() : d.accept() + "\n"); } catch (IllegalArgumentException e) { fail(e.getMessage()); } }
                case "match" -> { need(args, 2); Path f = Path.of(args.get(1)); if (!Files.isRegularFile(f)) fail("No such file: " + f);
                    try {
                        Story story = Story.read(f); Path w = out.resolve("stories").resolve(story.slug + ".words.json"), to = Check.matchFile(out, story.slug);
                        var result = new Match(s.db, out).run(story, Files.exists(w) ? Match.words(w, story) : Map.of());
                        Files.createDirectories(to.getParent()); Files.writeString(to, Json.write(result));
                        System.out.print(Match.summary(result)); System.out.println("\nWrote " + to + (Files.exists(w) ? "" : "\nFor better results put code words for each criterion in " + w + " and run this again."));
                    } catch (IllegalArgumentException e) { fail(e.getMessage()); } }
                case "report" -> { need(args, 2); Path f = Path.of(args.get(1)), st = args.size() > 2 ? Path.of(args.get(2)) : null; for (Path x : args.subList(1, args.size()).stream().map(Path::of).toList()) if (!Files.isRegularFile(x)) fail("No such file: " + x);
                    try {
                        var r = new Check(s.db, Rules.load(opt.containsKey("rules") ? Path.of(opt.get("rules")) : null)).report(f, st, out); Path to = out.resolve("stories").resolve(r.story() + ".report.md");
                        Files.createDirectories(to.getParent()); Files.writeString(to, r.markdown()); System.out.println(r.markdown().substring(0, r.markdown().indexOf("\n## ")));
                        if (!r.problems().isEmpty()) { System.out.println("Recorded with " + r.problems().size() + (r.problems().size() == 1 ? " remark:" : " remarks:")); r.problems().forEach(x -> System.out.println("  - " + x)); }
                        System.out.println("\nWrote " + to);
                    } catch (Capabilities.Invalid e) { System.out.println("Cannot read " + f + ", so there is nothing to record:"); e.problems.forEach(x -> System.out.println("  - " + x)); System.exit(1); }
                    catch (IllegalArgumentException e) { fail(e.getMessage()); } }
                case "verify" -> { need(args, 2); verify(s, Path.of(args.get(1))); }
            }
        }
    }
    /** Needs no index: whoever writes the story may not have the code. */
    private static void story(Path f) throws Exception {
        if (!Files.isRegularFile(f)) fail("No such file: " + f);
        Story.Checked c = Story.check(f);
        if (c.json() != null) c.changed().forEach(x -> System.out.println("  CHANGED  " + x)); c.remarks().forEach(x -> System.out.println("  LOOK AT  " + x)); c.problems().forEach(x -> System.out.println("  PROBLEM  " + x));
        if (c.json() == null) { System.out.println("NOT READY " + f + ": solve the problems and run this again. The file was not changed.\nIt must look like {\"title\": \"...\", \"criteria\": [{\"id\": \"AC1\", \"text\": \"...\"}]}"); System.exit(1); }
        if (!Files.readString(f).equals(c.json())) { Path tmp = Files.writeString(f.resolveSibling(f.getFileName() + ".tmp"), c.json()); Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING); }
        System.out.println("READY " + f + ": " + c.criteria() + (c.criteria() == 1 ? " criterion" : " criteria"));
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
        Extractor code = new Extractor(repo, rules); String inputs = inputs(code, rules, repo, cp, opt.get("source-path"));
        if (inputs != null && current(out, inputs)) { System.out.println("Up to date: no code, library or rule changed since the last index, so nothing was done."); return; }
        Project p = code.run(cp, opt.get("source-path"));
        FlowBuilder fb = new FlowBuilder(p, rules); fb.run();
        Files.createDirectories(out);
        Map<String, List<String>> diff; List<String> stale; int loaded;
        try (Store s = new Store(out.resolve("graph.db"))) { diff = s.save(p, fb, rules.fingerprint()); Capabilities c = new Capabilities(s.db); stale = c.recheck(); loaded = c.loaded().size(); }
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
        if (inputs != null) try (Store s = new Store(out.resolve("graph.db"))) { s.done(inputs); }          // last, so that an interrupted run is repeated
        System.out.printf("%nWrote %s (%.1fs)%n", out, (System.currentTimeMillis() - t0) / 1000.0);
    }

    /** A name for everything the index depends on, this program included. Null if that cannot be told. */
    private static String inputs(Extractor x, Rules rules, Path repo, String cp, String source) throws Exception {
        if (source != null) return null;
        Path self = Path.of(Main.class.getProtectionDomain().getCodeSource().getLocation().toURI()); if (!Files.isRegularFile(self)) return null;
        StringBuilder b = new StringBuilder(repo.toAbsolutePath().normalize() + "\n" + rules.fingerprint() + "\n" + Files.size(self) + " " + Files.getLastModifiedTime(self).toMillis() + "\n");
        if (cp != null) for (String e : cp.split(java.io.File.pathSeparator)) {
            if (e.isBlank()) continue; Path f = Path.of(e); if (Files.isDirectory(f)) return null;
            b.append(f.getFileName()).append(' ').append(Files.exists(f) ? Files.size(f) : -1).append('\n');
        }
        return Extractor.sha(b + x.inputs());
    }
    private static boolean current(Path out, String inputs) throws Exception {
        if (!Files.exists(out.resolve("graph.db")) || !Files.exists(out.resolve("report.md")) || !Files.isDirectory(out.resolve("flows"))) return false;
        try (Store s = new Store(out.resolve("graph.db")); Stream<Path> f = Files.list(out.resolve("flows"))) {
            if (s.outdated || !Store.info(s.db, "inputs").equals(List.of(inputs))) return false;
            try (Statement q = s.db.createStatement(); ResultSet r = q.executeQuery("select count(*) from flow")) { return r.getLong(1) == f.filter(y -> y.toString().endsWith(".json")).count(); }
        }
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
