package capmap;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.*;

/**
 * Checks a quote from any file of the repository, such as SQL or configuration that is in no flow. A quote from inside an indexed
 * method becomes evidence on that method, so that only a change to the method makes it stale. For other files the hash covers the
 * whole file, or in .properties and YAML the quoted setting only, because unrelated settings change all the time.
 */
final class Sources {
    /** code = the indexed method or field the quote is in, or null. check.line = where the quote is now. */
    record Found(String code, String hash, Capabilities.Check check) {}
    private record Text(String raw, String masked, String flat) {}
    private static final Pattern DOCS = Pattern.compile(".*\\.(md|adoc|asciidoc|rst|txt)"), SETTINGS = Pattern.compile(".*\\.(properties|ya?ml)"),
            SEARCHED = Pattern.compile(".*\\.(java|kt|groovy|scala|sql|xml|ya?ml|properties|graphqls?|proto|bpmn|dmn|drl|jsp|ftl|html?|jsx?|tsx?|vue|py|sh|tf|conf|toml|gradle|kts)");
    private static final int LARGEST = 5_000_000;

    private final Connection db; private final Path repo, out; private final String root; private final Set<Path> own = new HashSet<>(); private final Secrets secrets;
    private final Map<String, Text> texts = new HashMap<>(); private final Map<String, String> refused = new HashMap<>();

    /** own = the story and its check file: they contain the claim, so they cannot prove it. */
    Sources(Connection db, Path out, Rules rules, Path... own) throws Exception {
        this.db = db; this.out = out.toRealPath();
        List<String> was = Store.info(db, "repo");
        if (was.isEmpty() || !Files.isDirectory(Path.of(was.get(0)))) throw new Capabilities.Invalid(List.of("the repository that was indexed is not where it was; run capmap index again"));
        if (!Store.info(db, "rules").equals(List.of(rules.fingerprint()))) throw new Capabilities.Invalid(List.of("the index was made with other rules; pass the same --rules here, or run capmap index again"));
        root = was.get(0); repo = Path.of(root).toRealPath(); secrets = new Secrets(rules); secrets.learned(Store.info(db, "secret parameter"));
        for (Path p : own) if (p != null) this.own.add(p.toRealPath());
    }

    /** The path in one form: models write ./src/x, src\\x or the full path. */
    private static String path(String file) { return file.strip().replace('\\', '/').replaceFirst("^(\\./)+", ""); }
    String inRepo(String file) {
        String f = path(file);
        for (String r : List.of(repo.toString(), root)) if (f.startsWith(r.replace('\\', '/') + "/")) return f.substring(r.length() + 1);
        return f;
    }

    Found check(Capabilities.Evidence given) throws Exception {
        Capabilities.Evidence e = new Capabilities.Evidence(given.item(), null, inRepo(given.file()), given.line(), given.quote(), given.hash());
        Text t = read(e.file()); if (t == null) return no(refused.get(e.file()), e);
        List<int[]> at = Capabilities.places(t.masked, e.quote());
        if (e.hash() != null) {
            // judged before: any place that still has the same code around it will do
            Found best = null;
            for (int[] p : at) if (hash(e.file(), t, p).equals(e.hash()) && (best == null || Math.abs(p[0] - e.line()) < Math.abs(best.check.line() - e.line()))) best = new Found(null, e.hash(), new Capabilities.Check(false, null, p[0]));
            return best != null ? best : new Found(null, e.hash(), new Capabilities.Check(true, e.file() + " has changed", e.line()));
        }
        if (at.isEmpty()) return no(Capabilities.places(t.raw, e.quote()).isEmpty() ? "the quote is not in " + e.file() + ": " + Extractor.oneLine(e.quote(), 100) : "the quote contains a secret; quote a part of " + e.file() + " without it", e);
        if (at.size() > 1 && e.line() == 0) return no("the quote is in " + e.file() + " " + at.size() + " times (lines " + at.stream().limit(5).map(p -> "" + p[0]).collect(Collectors.joining(", ")) + "); say which with \"line\"", e);
        int[] p = at.stream().min(Comparator.comparingInt(x -> Math.abs(x[0] - e.line()))).get(); boolean inside = false;
        try (PreparedStatement q = db.prepareStatement("select id,hash,source,line_start from code_index where file=? and kind in ('METHOD','FIELD') and line_start<=? and line_end>=? and source is not null order by line_end-line_start")) {
            q.setString(1, e.file()); q.setInt(2, p[0]); q.setInt(3, p[0]);
            try (ResultSet r = q.executeQuery()) {
                while (r.next()) {
                    inside = true; String source = r.getString(3);
                    if (Capabilities.find(source, r.getInt(4), e.quote(), p[0]) == p[0] && t.flat.contains(flat(source))) return new Found(r.getString(1), r.getString(2), new Capabilities.Check(false, null, p[0]));
                }
            }
        }
        if (inside) return no("the quote starts in one method of " + e.file() + " and goes on after it, or the file changed after it was indexed; quote one method at a time, and run capmap index", e);
        return new Found(null, hash(e.file(), t, p), new Capabilities.Check(false, null, p[0]));
    }
    private static Found no(String reason, Capabilities.Evidence e) { return new Found(null, e.hash(), new Capabilities.Check(false, reason, e.line())); }
    private static String flat(String s) { return s.replaceAll("\\s+", " ").trim(); }

    /** p = first and last line of the quote. */
    private static String hash(String file, Text t, int[] p) {
        if (!SETTINGS.matcher(file.toLowerCase(Locale.ROOT)).matches()) return Extractor.sha(t.masked);
        String[] l = t.masked.split("\n", -1); StringBuilder b = new StringBuilder(); int in = indent(l[p[0] - 1]);
        if (!file.toLowerCase(Locale.ROOT).endsWith(".properties"))                         // YAML: the same line means something else under another key
            for (int i = p[0] - 2; i >= 0 && in > 0; i--) if (!l[i].isBlank() && !l[i].strip().startsWith("#") && indent(l[i]) < in) { in = indent(l[i]); b.insert(0, l[i].strip() + "\n"); }
        for (int i = p[0] - 1; i < p[1]; i++) b.append(l[i].strip()).append('\n');
        for (int i = p[1]; i < l.length && l[i - 1].endsWith("\\"); i++) b.append(l[i].strip()).append('\n');       // a value that goes on
        return Extractor.sha(b.toString());
    }
    private static int indent(String s) { int i = 0; while (i < s.length() && s.charAt(i) == ' ') i++; return i; }

    private Text read(String file) throws Exception {
        if (texts.containsKey(file)) return texts.get(file);
        String no = null; Text t = null;
        try {
            Path p = Path.of(file);
            if (p.isAbsolute() || p.startsWith("..") || file.contains("\\") || !p.normalize().toString().equals(file)) no = file + " must be a path from the root of the repository, such as src/main/resources/application.yml";
            else if (!Files.isRegularFile(p = repo.resolve(p))) no = "there is no file " + file + " in the repository";
            else if (!(p = p.toRealPath()).startsWith(repo)) no = file + " leads out of the repository";
            else if ((no = why(p)) != null) no = file + " " + no;
            else if (Files.size(p) > LARGEST) no = file + " is too large to check";
            else {
                String raw = new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replace("\r\n", "\n");
                if (raw.indexOf('\0') >= 0) no = file + " is not a text file";
                else { String n = file.toLowerCase(Locale.ROOT), m = n.matches(".*\\.(java|kt|groovy|scala)") ? secrets.mask(raw) : raw; if (!n.endsWith(".java")) m = secrets.maskText(m, n.matches(".*\\.(properties|ya?ml|env|conf|ini|toml|cfg|tfvars)|(.*/)?\\.env[^/]*")); t = new Text(raw, m, flat(m)); }
            }
        } catch (InvalidPathException e) { no = file + " is not a path"; }
        texts.put(file, t); refused.put(file, no); return t;
    }
    /** Files that say what the code should do, or were made from this very check, do not prove what it does. */
    private String why(Path p) {
        String r = repo.relativize(p).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        if (own.contains(p) || p.startsWith(out) || r.endsWith(".check.json") || r.startsWith("capabilities/") || r.startsWith(".claude/")) return "is not part of the code";
        if (DOCS.matcher(r).matches()) return "is documentation, which does not prove what the code does";
        if (Extractor.skip(repo, p)) return "is test code or build output, which does not prove what the application does";
        return null;
    }

    /** How often each word is found: word -> files that contain it. "gift card" also finds giftCards and gift_card, but "mute" does not find mutex. */
    Map<String, List<String>> search(Collection<String> words) throws Exception {
        Map<String, List<String>> found = new LinkedHashMap<>(); Map<String, Pattern> patterns = new HashMap<>();
        for (String w : words) { found.put(w, new ArrayList<>()); patterns.put(w, Pattern.compile("(?:(?<!\\p{L})|(?=\\p{Lu}))(?iu:" + Arrays.stream(w.trim().split("[\\s_-]+")).map(Pattern::quote).collect(Collectors.joining("[\\s_-]?")) + ")(?:e?[sdr]|ing|ers)?(?!\\p{Ll})")); }
        if (words.isEmpty()) return found;
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(repo, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path d, java.nio.file.attribute.BasicFileAttributes a) { return d.equals(out) || Set.of(".git", "node_modules", ".claude").contains(String.valueOf(d.getFileName())) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE; }
            @Override public FileVisitResult visitFile(Path f, java.nio.file.attribute.BasicFileAttributes a) { if (a.isRegularFile() && a.size() < LARGEST && SEARCHED.matcher(f.toString().toLowerCase(Locale.ROOT)).matches() && why(f) == null) files.add(f); return FileVisitResult.CONTINUE; }
            @Override public FileVisitResult visitFileFailed(Path f, java.io.IOException e) { return FileVisitResult.CONTINUE; }
        });
        Collections.sort(files);
        for (Path f : files) { String s = new String(Files.readAllBytes(f), StandardCharsets.UTF_8); for (String w : found.keySet()) if (patterns.get(w).matcher(s).find()) found.get(w).add(repo.relativize(f).toString().replace('\\', '/')); }
        return found;
    }
}
