package capmap;

import java.util.*;
import java.util.regex.*;

/**
 * Replaces secret values in Java source before it is parsed, so nothing built from it (flows, report, search index,
 * hashes) can contain them. Line numbers do not change. The names and shapes to look for are in the rules file.
 */
final class Secrets {
    static final String MASK = "[MASKED]";
    private static final String ID = "([A-Za-z_$][\\w$]*)";
    // Code just before a literal
    private static final Pattern ASSIGN = Pattern.compile(ID + "\\s*(?:\\[\\s*]\\s*)?(?:=|==|!=|\\+=)\\s*(?:new\\s+\\w+\\s*\\[\\s*]\\s*)?(\\{\\s*)?$");
    private static final Pattern IN_EXPRESSION = Pattern.compile(ID + "\\s*=(?!=)(?:[^;{}()=]|\\([^()]*\\)|[=!]=)*[?:+]\\s*$");       // x = cond ? "a" : "b"
    private static final Pattern OR_ELSE = Pattern.compile(ID + "\\s*=(?!=)[^;{}]*\\.\\s*orElse\\s*\\(\\s*$");
    private static final Pattern CONSTANT_PAIR = Pattern.compile("\\b(?:put|putIfAbsent|set|setProperty|getProperty|getOrDefault|add|of|entry|with)\\s*\\(\\s*[\\w$.]*?" + ID + "\\s*,\\s*$");
    private static final Pattern CALL = Pattern.compile(ID + "\\s*\\(\\s*$");
    private static final Pattern ON = Pattern.compile(ID + "\\s*(?:\\(\\s*\\))?\\s*\\.\\s*(?:equals|equalsIgnoreCase|contentEquals|compareTo|matches|encode|orElse)\\s*\\(\\s*$");
    private static final Pattern EQUALS_SECOND = Pattern.compile("\\bequals\\s*\\(\\s*[\\w.$]*?" + ID + "\\s*(?:\\(\\s*\\))?\\s*,\\s*$");
    private static final Pattern EQUALS_FIRST = Pattern.compile("\\bequals\\s*\\(\\s*$");
    private static final Pattern PAIR = Pattern.compile("\"([\\w.\\-]+)\"\\s*,\\s*$");
    private static final Pattern ENCLOSING = Pattern.compile("([\\w$.]+)\\s*\\(([^(){}]*)$");
    // Code just after a literal
    private static final Pattern THEN_EQUALS = Pattern.compile("^\\s*\\.\\s*(?:equals|equalsIgnoreCase|contentEquals)\\s*\\(\\s*[\\w.$]*?" + ID + "\\s*(?:\\(\\s*\\))?\\s*\\)");
    private static final Pattern THEN_ARG = Pattern.compile("^\\s*,\\s*[\\w.$]*?" + ID + "\\s*(?:\\(\\s*\\))?\\s*\\)");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}:]*):([^}]+)}");

    private final Set<String> names, harmless, calls, common; private final List<Pattern> values = new ArrayList<>();
    private final Pattern inText, inComment, inJson;
    int count;

    Secrets(Rules rules) {
        names = lower(rules.set("secret.names")); harmless = lower(rules.set("secret.harmless")); calls = rules.set("secret.calls"); common = rules.set("secret.common");
        for (String v : rules.startingWith("secret.value.")) values.add(Pattern.compile(v));
        String any = "(?:" + String.join("|", names.stream().map(n -> String.join("[_.-]?", n.split(""))).toList()) + ")";
        String value = "('[^']+'|[^\\s&;,\"'\\\\)?:#$%{<\\[][^\\s&;,\"'\\\\)]*)";
        inText = Pattern.compile("(?i)([\\w.\\-]*" + any + "[\\w.\\-]*)(=(?:\\\\?\")?)" + value);
        inComment = Pattern.compile("(?i)([\\w.\\-]*" + any + "[\\w.\\-]*)(\\s*[:=]\\s*\"?)" + value);
        inJson = Pattern.compile("(?i)(\\\\?\"[\\w.\\-]*" + any + "[\\w.\\-]*\\\\?\"\\s*:\\s*\\\\?\")([^\"\\\\]+)");
    }
    private static Set<String> lower(Set<String> s) { Set<String> o = new LinkedHashSet<>(); for (String x : s) o.add(plain(x)); return o; }
    private static String plain(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    /** True for names such as dbPassword or API_KEY_PROD, false for TOKEN_HEADER or password.reset.topic. */
    private boolean secret(String name) {
        String n = plain(name);
        return names.stream().anyMatch(n::contains) && harmless.stream().noneMatch(n::endsWith);
    }
    private boolean endsSecret(String name) { String n = plain(name); return names.stream().anyMatch(n::endsWith); }

    /** One pair of round brackets: the name before it and its arguments, with where the string literals in them start. */
    private static final class Brackets { String name = "", self, parent; final List<StringBuilder> args = new ArrayList<>(List.of(new StringBuilder())); final List<int[]> literals = new ArrayList<>(); }
    private static final Pattern NAME = Pattern.compile(ID + "\\s*(?:<[^()]*>)?\\s*$"), GENERIC = Pattern.compile("<[\\w\\s,.?&$@\\[\\]<>]*>"), IDENTIFIER = Pattern.compile("(?:[\\w$]+\\s*\\.\\s*)*" + ID),
            TEXT_PARAMETER = Pattern.compile("(?s).*\\b(?:String|CharSequence|char\\s*\\[\\s*])\\s*(?:\\.\\.\\.)?\\s*" + ID + "\\s*");
    private final Set<String> parameters = new HashSet<>();                      // "login/2/1": the second of the two arguments of login

    /** Learns which parameters take a secret, from the names they were given. Call it for every file before the first mask(). */
    void learn(String s) {
        if (!TEXT_PARAMETER_QUICK.matcher(s).find()) return;
        brackets(s, b -> { for (int i = 0; i < b.args.size(); i++) { Matcher m = TEXT_PARAMETER.matcher(b.args.get(i)); if (m.matches() && secret(m.group(1))) parameters.add(b.name + "/" + b.args.size() + "/" + i); } });
    }
    private static final Pattern TYPE = Pattern.compile("\\b(?:class|record|enum)\\s+(\\w+)(?:[^{;]*?\\bextends\\s+(\\w+))?");
    private static final Pattern TEXT_PARAMETER_QUICK = Pattern.compile("(?:String|CharSequence|char\\s*\\[\\s*])\\s*(?:\\.\\.\\.)?\\s*[\\w$]+\\s*[,)]");

    List<String> learned() { return parameters.stream().sorted().toList(); }
    void learned(Collection<String> p) { parameters.addAll(p); }

    /** Finds the literals passed to such parameters, and the variables: createUser(MAIL, CRED) makes CRED = "x" a secret in this file. */
    private void passed(String s, Set<Integer> literals, Set<String> variables) {
        if (parameters.isEmpty()) return;
        brackets(s, b -> {
            if (common.contains(b.name)) return;
            for (int i = 0; i < b.args.size(); i++) {
                if (!parameters.contains(b.name + "/" + b.args.size() + "/" + i)) continue;
                for (int[] l : b.literals) if (l[0] == i) literals.add(l[1]);
                Matcher m = IDENTIFIER.matcher(b.args.get(i).toString().strip()); if (m.matches()) variables.add(m.group(1));
            }
        });
    }
    private static void brackets(String s, java.util.function.Consumer<Brackets> found) {
        Deque<Brackets> open = new ArrayDeque<>(); open.push(new Brackets()); StringBuilder last = open.peek().args.get(0);
        Matcher generic = GENERIC.matcher(s);
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i); Brackets b = open.peek(); last = b.args.get(b.args.size() - 1);
            if (s.startsWith("//", i)) { int e = s.indexOf('\n', i); i = e < 0 ? s.length() : e; }
            else if (s.startsWith("/*", i)) { int e = s.indexOf("*/", i + 2); i = e < 0 ? s.length() : e + 2; last.append(' '); }
            else if (c == '\'') { i = close(s, i + 1, "'"); last.append("''"); }
            else if (c == '"') { b.literals.add(new int[]{b.args.size() - 1, i}); String q = s.startsWith("\"\"\"", i) ? "\"\"\"" : "\""; i = close(s, i + q.length(), q); last.append("\"\""); }
            else if (c == '<' && generic.region(i, s.length()).lookingAt()) { last.append(generic.group()); i = generic.end(); }
            else if (c == '(' || c == '{' || c == '[') {
                Brackets n = new Brackets(); n.self = b.self; n.parent = b.parent;
                if (c == '{') { Matcher t = TYPE.matcher(last); while (t.find()) { n.self = t.group(1); n.parent = t.group(2); } last.setLength(0); }
                if (c == '(') { Matcher m = NAME.matcher(last.substring(Math.max(0, last.length() - 200))); n.name = !m.find() ? "" : m.group(1).equals("this") && b.self != null ? b.self : m.group(1).equals("super") && b.parent != null ? b.parent : m.group(1); }
                last.append(c); open.push(n); i++;
            } else if (c == ')' || c == '}' || c == ']') {
                if (open.size() > 1) { open.pop(); if (c == ')' && !b.name.isEmpty()) found.accept(b); b = open.peek(); b.args.get(b.args.size() - 1).append(c); } i++;
            } else if (c == ',' && open.size() > 1) { b.args.add(new StringBuilder()); i++; }
            else if (c == ';') { last.setLength(0); i++; }
            else { last.append(c); i++; }
        }
    }

    String mask(String s) {
        Set<Integer> passed = new HashSet<>(); Set<String> variables = new HashSet<>(); passed(s, passed, variables);
        StringBuilder out = new StringBuilder(s.length()), seen = new StringBuilder();   // seen = the code so far, without comments
        int i = 0, lastEnd = -1; boolean lastInArray = false;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (s.startsWith("//", i) || s.startsWith("/*", i)) {
                boolean block = s.charAt(i + 1) == '*';
                int e = block ? s.indexOf("*/", i + 2) : s.indexOf('\n', i); e = e < 0 ? s.length() : block ? e + 2 : e;
                out.append(shapes(replace(inComment, s.substring(i, e)))); seen.append(' '); i = e;
            } else if (c == '\'') {
                int e = close(s, i + 1, "'"); out.append(s, i, e); seen.append(s, i, e); i = e;
            } else if (c == '"') {
                String q = s.startsWith("\"\"\"", i) ? "\"\"\"" : "\""; int e = close(s, i + q.length(), q);
                String lit = s.substring(i, e), body = e - i >= 2 * q.length() ? lit.substring(q.length(), lit.length() - q.length()) : "";
                String before = seen.substring(Math.max(0, seen.length() - 400)), after = s.substring(e, Math.min(s.length(), e + 200));
                String gap = lastEnd < 0 ? null : seen.substring(lastEnd);
                boolean joined = gap != null && (gap.matches("\\s*\\+\\s*") || lastInArray && gap.matches("\\s*,\\s*"));
                boolean[] array = {joined && lastInArray};
                boolean hide = hideable(body) && (joined || passed.contains(i) || isSecret(body, before, after, array, variables));
                seen.append(lit);
                if (hide) {
                    out.append(q).append(q.length() == 3 ? "\n" : "").append(MASK);
                    if (q.length() == 3) out.append("\n".repeat(Math.max(0, (int) body.chars().filter(x -> x == '\n').count() - 1)));   // keep later line numbers right
                    out.append(q); count++; lastEnd = seen.length(); lastInArray = array[0];
                } else { out.append(q).append(shapes(replace(inJson, replace(inText, placeholders(body))))).append(e - i >= 2 * q.length() ? q : ""); lastEnd = -1; }
                i = e;
            } else { out.append(c); seen.append(c); i++; }
        }
        return out.toString();
    }
    private static int close(String s, int from, String quote) {
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == '\\') { i++; continue; }
            if (s.startsWith(quote, i)) return i + quote.length();
            if (quote.length() == 1 && s.charAt(i) == '\n') return i;
        }
        return s.length();
    }
    /** An empty string or a bare ${placeholder} gives nothing away. */
    private static boolean hideable(String v) { return v.matches("(?s).*[A-Za-z0-9].*") && !v.matches("\\$\\{[^:}]*}|#\\{[^'}]*}"); }

    private boolean isSecret(String v, String before, String after, boolean[] array, Set<String> variables) {
        Matcher m = ASSIGN.matcher(before);
        if (m.find()) { array[0] = m.group(2) != null; return (secret(m.group(1)) || variables.contains(m.group(1))) && !namesItself(m.group(1), v); }
        if ((m = IN_EXPRESSION.matcher(before)).find() && secret(m.group(1))) return true;
        if ((m = OR_ELSE.matcher(before)).find() && secret(m.group(1)) || (m = CONSTANT_PAIR.matcher(before)).find() && secret(m.group(1))) return true;
        if ((m = ON.matcher(before)).find()) return secret(m.group(1));
        if ((m = EQUALS_SECOND.matcher(before)).find()) return secret(m.group(1));
        if (EQUALS_FIRST.matcher(before).find()) return (m = THEN_ARG.matcher(after)).find() && secret(m.group(1));
        if ((m = CALL.matcher(before)).find() && endsSecret(m.group(1))) return !namesItself(m.group(1), v);
        if ((m = THEN_EQUALS.matcher(after)).find() && secret(m.group(1))) return true;
        Matcher call = ENCLOSING.matcher(before);
        if (!call.find()) return false;
        String name = call.group(1).substring(call.group(1).lastIndexOf('.') + 1);
        if (calls.contains(name) && call.group(2).contains(",")) return true;                             // getConnection(url, "user", "pass")
        boolean list = call.group(1).matches("(?:.*\\.)?(?:List|Set|Arrays|Stream)\\.\\w+"), error = name.matches("reject.*|.*Error|.*Exception");
        return !list && !error && (m = PAIR.matcher(before)).find() && endsSecret(m.group(1));            // put("password", "x")
    }
    /** PASSWORD = "password" is a field name, not a password. */
    private static boolean namesItself(String id, String v) { return id.equals(id.toUpperCase(Locale.ROOT)) && plain(id).equals(plain(v)); }

    private String placeholders(String v) {
        return PLACEHOLDER.matcher(v).replaceAll(r -> {
            if (!secret(r.group(1)) || !hideable(r.group(2))) return Matcher.quoteReplacement(r.group());
            count++; return Matcher.quoteReplacement("${" + r.group(1) + ":" + MASK + "}"); });
    }
    /** Keeps everything up to the value, which is always the last group. */
    private String replace(Pattern p, String v) {
        return p.matcher(v).replaceAll(r -> {
            String name = r.group(1).replaceAll("[\\s\":\\\\]+$", "");
            if (!secret(name) || r.group(r.groupCount()).startsWith(MASK)) return Matcher.quoteReplacement(r.group());
            count++; return Matcher.quoteReplacement(r.group().substring(0, r.start(r.groupCount()) - r.start()) + MASK); });
    }
    private String shapes(String v) {
        for (Pattern p : values) v = p.matcher(v).replaceAll(r -> {
            count++; return Matcher.quoteReplacement(MASK + "\n".repeat((int) r.group().chars().filter(x -> x == '\n').count())); });
        return v;
    }

    // ---- files that are not Java: settings, SQL, XML, JSON, scripts ----
    private static final Pattern SETTING = Pattern.compile("^([\\s#>-]*(?:export\\s+)?[\"']?)([\\w.\\-\\[\\]/]+)([\"']?\\s*[:=]\\s*)(.*)$"), LIST_ITEM = Pattern.compile("^(\\s*-\\s+)([^:]+)$");
    private static final Pattern QUOTED = Pattern.compile("([\\w.\\-]+)([\"'`]?\\s*(?::=|=>|[:=])\\s*)(\"[^\"\\n]+\"|'[^'\\n]+'|`[^`\\n]+`)"), SQL_PASSWORD = Pattern.compile("(?i)(\\b(?:password|identified\\s+by)\\s+)('[^'\\n]+'|\"[^\"\\n]+\")");
    private static final Pattern TAG = Pattern.compile("<([\\w.:-]+)(?:\\s[^<>]*)?>([^<]+)(?=</)"), NAMED = Pattern.compile("(?:name|key|id)\\s*=\\s*[\"']([\\w.\\-]+)[\"'][^<>]*?(?:\\bvalue\\s*=\\s*[\"']([^\"']+)|>([^<]+)(?=</))");

    /** Goes by names, because these files have no variables to follow. Rather hides too much: then a shorter quote is needed. Line numbers do not change. */
    String maskText(String s, boolean settings) {
        StringBuilder b = new StringBuilder(); int block = -1; boolean text = false, first = true;                  // inside "password: |" or a list of tokens
        for (String l : s.split("\n", -1)) {
            int in = l.length() - l.stripLeading().length(); Matcher m;
            if (!first) b.append('\n'); first = false;
            if (!settings) { b.append(l); continue; }
            if (block >= 0 && !l.isBlank() && (in > block || !text && in == block && l.strip().startsWith("- "))) {
                if (text) { b.append(l, 0, in).append(MASK); continue; }
                if ((m = LIST_ITEM.matcher(l)).matches()) { b.append(m.group(1)).append(value(m.group(2))); continue; }
            } else if (!l.isBlank()) block = -1;
            if ((m = SETTING.matcher(l)).matches() && secret(m.group(2))) {
                String v = m.group(4).strip(); text = v.matches("[|>][-+\\d]*(\\s+#.*)?");
                if (text || v.isEmpty()) { block = in; b.append(l); }
                else b.append(m.group(1)).append(m.group(2)).append(m.group(3)).append(value(m.group(4)));
            } else b.append(l);
        }
        String r = QUOTED.matcher(b).replaceAll(x -> Matcher.quoteReplacement(secret(x.group(1)) ? x.group(1) + x.group(2) + value(x.group(3)) : x.group()));
        r = SQL_PASSWORD.matcher(r).replaceAll(x -> Matcher.quoteReplacement(x.group(1) + value(x.group(2))));
        r = TAG.matcher(r).replaceAll(x -> Matcher.quoteReplacement(secret(x.group(1)) ? x.group().substring(0, x.start(2) - x.start()) + value(x.group(2)) : x.group()));
        r = NAMED.matcher(r).replaceAll(x -> { int g = x.group(2) != null ? 2 : 3; return Matcher.quoteReplacement(secret(x.group(1)) ? x.group().substring(0, x.start(g) - x.start()) + value(x.group(g)) + x.group().substring(x.end(g) - x.start()) : x.group()); });
        return shapes(placeholders(r).lines().map(l -> replace(inText, replace(inComment, l))).collect(java.util.stream.Collectors.joining("\n")) + (r.endsWith("\n") ? "\n" : ""));      // by line: "token:" may head a block of other settings
    }
    /** ${DB_PASSWORD} gives nothing away; ${DB_PASSWORD:x} gives away x. */
    private static String value(String v) {
        String plain = v.strip().replaceAll("^[\"'`]|[\"'`]$", "");
        if (!hideable(plain) || plain.matches("(?i)(true|false|null)(\\s+#.*)?|[:?@]\\w+|\\$\\{[^:}]*}\\s+#.*") || plain.startsWith(MASK)) return v;
        String q = !v.isEmpty() && "\"'`".indexOf(v.charAt(0)) >= 0 ? v.substring(0, 1) : ""; Matcher p = Pattern.compile("^\\$\\{([^:}]*):.*}$").matcher(plain);
        return q + (p.matches() ? "${" + p.group(1) + ":" + MASK + "}" : MASK) + q + "\n".repeat((int) v.chars().filter(c -> c == '\n').count());
    }
}
