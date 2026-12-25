package capmap;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.util.*;
import java.util.stream.*;
import javax.lang.model.element.Modifier;

/**
 * Lombok writes getters, setters, constructors and builders at compile time, so they are in no source file. Without them the compiler
 * loses the type of order.getStatus() and cannot follow anything after it. This declares them, without bodies, just before the closing
 * brace of the class: no line moves, and everything between the markers is left out of the index and of every hash.
 */
final class Lombok {
    static final String START = "/*capmap{*/", END = "/*}capmap*/";
    private static final Set<String> USED = Set.of("Getter", "Setter", "Data", "Value", "Builder", "SuperBuilder", "With", "NoArgsConstructor", "AllArgsConstructor", "RequiredArgsConstructor");
    private Lombok() {}

    static String declare(String text, CompilationUnitTree unit, SourcePositions pos) {
        TreeMap<Integer, String> at = new TreeMap<>(Comparator.reverseOrder());
        new TreeScanner<Void, Void>() {
            @Override public Void visitClass(ClassTree c, Void x) {
                super.visitClass(c, x);
                int end = (int) pos.getEndPosition(unit, c) - 1; String s = members(c);
                if (!s.isEmpty() && end > 0 && end < text.length() && text.charAt(end) == '}') at.put(end, START + s + END);
                return null;
            }
        }.scan(unit, null);
        if (at.isEmpty()) return text;
        StringBuilder b = new StringBuilder(text); at.forEach(b::insert); return b.toString();
    }

    private static AnnotationTree ann(ModifiersTree m, String... names) {
        for (AnnotationTree a : m.getAnnotations()) if (List.of(names).contains(Extractor.simple(a.getAnnotationType().toString()))) return a;
        return null;
    }
    private static String arg(AnnotationTree a, String name) {
        if (a != null) for (ExpressionTree e : a.getArguments()) if (e instanceof AssignmentTree s && s.getVariable().toString().equals(name)) return s.getExpression() instanceof LiteralTree l ? String.valueOf(l.getValue()) : s.getExpression().toString();
        return null;
    }
    /** The annotation is there and does not switch the member off. */
    private static boolean on(AnnotationTree a) { return a != null && !a.toString().contains("AccessLevel.NONE") && !a.toString().contains("(NONE)"); }
    private static boolean flag(ModifiersTree m, Modifier f) { return m.getFlags().contains(f); }

    private static String members(ClassTree c) {
        List<VariableTree> fields = new ArrayList<>(); List<MethodTree> methods = new ArrayList<>(); Set<String> names = new HashSet<>(), nested = new HashSet<>();
        for (Tree t : c.getMembers()) {
            if (t instanceof VariableTree v && !flag(v.getModifiers(), Modifier.STATIC)) fields.add(v);
            if (t instanceof MethodTree m) { methods.add(m); names.add(m.getName().toString().toLowerCase(Locale.ROOT)); }
            if (t instanceof ClassTree n) nested.add(n.getSimpleName().toString());
        }
        ModifiersTree mods = c.getModifiers();
        if (c.getSimpleName().isEmpty() || Stream.concat(Stream.of(mods), Stream.concat(fields.stream().map(VariableTree::getModifiers), methods.stream().map(MethodTree::getModifiers)))
                .noneMatch(m -> m.getAnnotations().stream().anyMatch(a -> USED.contains(Extractor.simple(a.getAnnotationType().toString()))))) return "";
        String type = c.getSimpleName().toString(), params = c.getTypeParameters().stream().map(p -> p.getName().toString()).collect(Collectors.joining(", ")),
                bounds = c.getTypeParameters().stream().map(Object::toString).collect(Collectors.joining(", ")), self = params.isEmpty() ? type : type + "<" + params + ">", own = params.isEmpty() ? "" : "<" + bounds + "> ";
        AnnotationTree data = ann(mods, "Data"), value = ann(mods, "Value"); boolean isValue = value != null && !value.getArguments().stream().anyMatch(a -> a.toString().contains("$") || a instanceof LiteralTree);     // Spring has a @Value too
        boolean record = c.getKind() == Tree.Kind.RECORD; StringBuilder b = new StringBuilder();
        if (!record) for (VariableTree v : fields) {
            ModifiersTree f = v.getModifiers(); String n = v.getName().toString(), t = String.valueOf(v.getType());
            AnnotationTree g = ann(f, "Getter"), s = ann(f, "Setter"), acc = ann(f, "Accessors") != null ? ann(f, "Accessors") : ann(mods, "Accessors");
            boolean fluent = "true".equals(arg(acc, "fluent")), chain = fluent || "true".equals(arg(acc, "chain")), is = t.equals("boolean") && n.matches("is[A-Z].*");
            String base = is ? n.substring(2) : n, cap = base.isEmpty() ? base : Character.toUpperCase(base.charAt(0)) + base.substring(1);
            String get = fluent ? n : (t.equals("boolean") ? "is" : "get") + cap, set = fluent ? n : "set" + cap;
            if ((g != null ? on(g) : on(ann(mods, "Getter")) || data != null || isValue) && !names.contains(get.toLowerCase(Locale.ROOT))) b.append("public ").append(t).append(' ').append(get).append("(){throw null;}");
            if ((s != null ? on(s) : on(ann(mods, "Setter")) || data != null) && !flag(f, Modifier.FINAL) && !names.contains(set.toLowerCase(Locale.ROOT)))
                b.append("public ").append(chain ? self : "void").append(' ').append(set).append('(').append(t).append(" v){throw null;}");
            if ((ann(f, "With") != null || ann(mods, "With") != null) && !names.contains("with" + cap.toLowerCase(Locale.ROOT))) b.append("public ").append(self).append(" with").append(cap).append('(').append(t).append(" v){throw null;}");
        }
        List<VariableTree> all = fields.stream().filter(v -> !(flag(v.getModifiers(), Modifier.FINAL) || isValue) || v.getInitializer() == null).toList(),
                required = all.stream().filter(v -> flag(v.getModifiers(), Modifier.FINAL) || isValue || v.getInitializer() == null && ann(v.getModifiers(), "NonNull") != null).toList();
        AnnotationTree no = ann(mods, "NoArgsConstructor"), aa = ann(mods, "AllArgsConstructor"), ra = ann(mods, "RequiredArgsConstructor");
        boolean written = record || methods.stream().anyMatch(m -> m.getReturnType() == null); Set<String> made = new HashSet<>();
        if (no != null) constructor(b, made, type, self, own, List.of(), arg(no, "staticName"));
        if (aa != null) constructor(b, made, type, self, own, all, arg(aa, "staticName"));
        if (ra != null) constructor(b, made, type, self, own, required, arg(ra, "staticName"));
        if (!written && no == null && aa == null && ra == null) {
            if (isValue) constructor(b, made, type, self, own, all, arg(value, "staticConstructor")); else if (data != null) constructor(b, made, type, self, own, required, arg(data, "staticConstructor"));
        }
        if (ann(mods, "Builder") != null) builder(b, ann(mods, "Builder"), nested, type, self, own, params, bounds, record ? fields : all);
        for (MethodTree m : methods) if (ann(m.getModifiers(), "Builder") != null && m.getReturnType() == null) builder(b, ann(m.getModifiers(), "Builder"), nested, type, self, own, params, bounds, m.getParameters());
        if (ann(mods, "SuperBuilder") != null && params.isEmpty() && nested.add(type + "Builder")) {
            String name = type + "Builder", parent = c.getExtendsClause() == null ? null : c.getExtendsClause().toString().replaceAll("<.*", "");
            b.append("public static ").append(name).append("<?,?> builder(){throw null;}public ").append(name).append("<?,?> toBuilder(){throw null;}public static abstract class ").append(name).append("<C_ extends ").append(type).append(",B_ extends ").append(name).append("<C_,B_>>");
            if (parent != null) b.append(" extends ").append(parent).append('.').append(Extractor.simple(parent)).append("Builder<C_,B_>");
            b.append('{'); setters(b, "B_", all); b.append("public C_ build(){throw null;}}");
        }
        return b.toString();
    }
    private static void constructor(StringBuilder b, Set<String> made, String type, String self, String own, List<VariableTree> f, String of) {
        String p = IntStream.range(0, f.size()).mapToObj(i -> f.get(i).getType() + " v" + i).collect(Collectors.joining(","));
        if (made.add(f.stream().map(v -> v.getType().toString()).toList().toString())) b.append("public ").append(type).append('(').append(p).append("){}");
        if (of != null && !of.isEmpty()) b.append("public static ").append(own).append(self).append(' ').append(of).append('(').append(p).append("){throw null;}");
    }
    private static void builder(StringBuilder b, AnnotationTree a, Set<String> nested, String type, String self, String own, String params, String bounds, List<? extends VariableTree> f) {
        String name = arg(a, "builderClassName") != null ? arg(a, "builderClassName") : type + "Builder", full = params.isEmpty() ? name : name + "<" + params + ">";
        String start = arg(a, "builderMethodName") != null ? arg(a, "builderMethodName") : "builder", end = arg(a, "buildMethodName") != null ? arg(a, "buildMethodName") : "build";
        if (!start.isEmpty()) b.append("public static ").append(own).append(full).append(' ').append(start).append("(){throw null;}");
        if ("true".equals(arg(a, "toBuilder"))) b.append("public ").append(full).append(" toBuilder(){throw null;}");
        if (!nested.add(name)) return;                                      // written by hand in part: the compiler sees that part
        b.append("public static class ").append(name).append(params.isEmpty() ? "" : "<" + bounds + ">").append('{'); setters(b, full, f); b.append("public ").append(self).append(' ').append(end).append("(){throw null;}}");
    }
    private static void setters(StringBuilder b, String returns, List<? extends VariableTree> f) {
        for (VariableTree v : f) {
            String n = v.getName().toString(), t = String.valueOf(v.getType()); AnnotationTree many = ann(v.getModifiers(), "Singular");
            b.append("public ").append(returns).append(' ').append(n).append('(').append(t).append(" v){throw null;}");
            if (many == null) continue;
            String one = many.getArguments().isEmpty() ? n.replaceAll("ies$", "y").replaceAll("s$", "") : many.getArguments().get(0).toString().replaceAll(".*=|[\" ]", "");
            if (!one.equals(n)) b.append("public ").append(returns).append(' ').append(one).append(t.contains("Map") ? "(Object k,Object v){throw null;}" : "(Object v){throw null;}");
        }
    }
}
