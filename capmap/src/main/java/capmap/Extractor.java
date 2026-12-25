package capmap;

import capmap.Model.*;
import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.stream.*;
import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.*;
import javax.tools.*;

/** Reads Java source with the JDK's own compiler, so names and overloads resolve exactly as javac resolves them. */
final class Extractor {
    private final Path repo; private final Rules rules; private final Project project = new Project();
    private Trees trees; private Types types; private Elements elements;
    private final Map<String, TypeElement> typeElements = new HashMap<>();
    private final Map<String, String> constants = new HashMap<>();
    private final Set<String> packages = new HashSet<>();
    private final Set<String> alwaysThrows = new HashSet<>();           // helpers such as Asserts.fail(..)
    private final Set<String> lombokMethods = new HashSet<>();          // declared by Lombok.declare
    private static final Set<String> BUILDER = Set.of("Builder", "SuperBuilder");
    private record Composed(Base by, ClassTree tree) {}
    private final Map<String, Composed> composed = new HashMap<>();      // annotations declared in the project
    private final Map<String, Integer> methodNames = new HashMap<>();   // "name/argCount" seen in the project

    Extractor(Path repo, Rules rules) { this.repo = repo.toAbsolutePath().normalize(); this.rules = rules; }

    Project run(String classpath, String sourcepath) throws IOException {
        List<Path> files = sources();
        if (files.isEmpty()) throw new IllegalArgumentException("No Java files found under " + repo);
        project.files = files.size();
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        if (javac == null) throw new IllegalStateException("capmap needs a JDK, not a JRE");
        List<String> opts = new ArrayList<>(List.of("-proc:none",
                "-implicit:none", "-Xmaxerrs", "1000000", "-nowarn", "-XDshould-stop.ifError=ATTR", "-g:none",
                "-encoding", "UTF-8", "-classpath", classpath == null ? "" : classpath));
        opts.addAll(List.of("-sourcepath", sourcepath == null ? "" : sourcepath));
        var fm = javac.getStandardFileManager(d -> {}, null, StandardCharsets.UTF_8);
        Set<String> missing = new TreeSet<>();
        JavacTask task = (JavacTask) javac.getTask(null, fm, d -> {
            if (d.getKind() == Diagnostic.Kind.ERROR && "compiler.err.doesnt.exist".equals(d.getCode()) && d.getSource() != null
                    && Path.of(d.getSource().toUri()).startsWith(repo) && !d.getMessage(Locale.ENGLISH).contains("lombok"))
                missing.add(d.getMessage(Locale.ENGLISH).lines().findFirst().orElse(""));
        }, opts, null, masked(files));
        List<CompilationUnitTree> units = new ArrayList<>();
        for (CompilationUnitTree u : task.parse()) units.add(u);
        task.analyze();
        trees = Trees.instance(task); types = task.getTypes(); elements = task.getElements();

        for (var u : units) if (u.getPackageName() != null) packages.add(u.getPackageName().toString());
        for (var u : units) new Names(u).scan(u, null);
        for (var u : units) new Declarations(u).scan(u, null);
        dispatch();
        for (var u : units) if (!proto(u.getSourceFile().toUri().getPath())) new Calls(u).scan(u, null);
        if (!missing.isEmpty()) project.warnings.add(missing.size() + " library packages are not on the classpath, so some calls "
                + "cannot be confirmed. Pass --classpath (see README).");
        if (project.failed > 0) project.warnings.add("capmap failed on " + project.failed + " call(s). They are listed as unresolved.");
        scanOtherFiles();
        return project;
    }

    /** The compiler only ever sees source with the secrets already taken out. */
    private List<JavaFileObject> masked(List<Path> files) throws IOException {
        Secrets secrets = new Secrets(rules); for (Path f : files) if (!proto(f.toString().replace('\\', '/'))) secrets.learn(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
        List<JavaFileObject> out = new ArrayList<>(); Map<java.net.URI, String> lombok = new LinkedHashMap<>();
        for (Path f : files) {
            String text = secrets.mask(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
            if (text.contains("lombok.")) lombok.put(f.toUri(), text); else out.add(file(f.toUri(), text));
        }
        project.secrets = secrets.count; project.secretParameters = secrets.learned(); project.repo = repo;
        if (!lombok.isEmpty()) {
            JavacTask task = (JavacTask) ToolProvider.getSystemJavaCompiler().getTask(null, null, d -> {}, List.of("-proc:none"), null, lombok.entrySet().stream().map(e -> file(e.getKey(), e.getValue())).toList());
            SourcePositions pos = Trees.instance(task).getSourcePositions();
            for (CompilationUnitTree u : task.parse()) { var uri = u.getSourceFile().toUri(); out.add(file(uri, Lombok.declare(lombok.get(uri), u, pos))); }
        }
        return out;
    }
    private static JavaFileObject file(java.net.URI uri, String text) {
        return new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) { @Override public CharSequence getCharContent(boolean ignore) { return text; } };
    }

    private List<Path> sources() throws IOException {
        try (Stream<Path> s = Files.walk(repo)) {
            return s.filter(p -> p.toString().endsWith(".java") && !skip(p)
                    && !p.endsWith("package-info.java") && !p.endsWith("module-info.java")).sorted().toList();
        }
    }
    /** Changes when anything that can change the index does: the files read, or the names of files that are only counted. */
    String inputs() throws IOException {
        StringBuilder b = new StringBuilder();
        try (Stream<Path> s = Files.walk(repo)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile).filter(x -> !skip(x)).sorted()::iterator) {
                String n = p.getFileName().toString();
                if (n.matches(".*\\.(kt|groovy|bpmn)")) b.append(repo.relativize(p)).append('\n');
                if (n.endsWith(".java") || n.endsWith(".xml")) b.append(repo.relativize(p)).append(' ').append(sha(new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1))).append('\n');
            }
        }
        return sha(b.toString());
    }
    /** Message classes and service stubs written by protoc. They are treated like a library: an implementation of a gRPC service is an entry point, and nothing is followed into them. */
    private static boolean proto(String file) { return file.matches(".*/(generated-sources|generated)/(sources?/)?proto.*"); }
    private boolean skip(Path p) { return skip(repo, p); }
    /** Test code and build output. */
    static boolean skip(Path repo, Path p) {
        String r = "/" + repo.relativize(p).toString().replace('\\', '/');
        if (r.contains("/target/generated-sources/") || r.contains("/build/generated/")) return false;       // OpenAPI, MapStruct, jOOQ output
        return r.toLowerCase(Locale.ROOT).matches(".*/src/[^/]*test[^/]*/.*") || r.contains("/target/") || r.contains("/build/") || r.contains("/.git/")
                || r.contains("/node_modules/");
    }
    private void scanOtherFiles() throws IOException {
        int kotlin = 0, bpmn = 0, xml = 0;
        try (Stream<Path> s = Files.walk(repo)) {
            for (Path p : (Iterable<Path>) s.filter(Files::isRegularFile).filter(x -> !skip(x))::iterator) {
                String n = p.getFileName().toString();
                if (n.endsWith(".kt") || n.endsWith(".groovy")) kotlin++;
                if (n.endsWith(".bpmn")) bpmn++;
                if (n.endsWith(".xml") && Files.size(p) < 5_000_000) {
                    String x = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                    if (x.contains("springframework.org/schema/beans")) xml++;
                    var ns = java.util.regex.Pattern.compile("<mapper\\s+namespace\\s*=\\s*\"([^\"]+)\"").matcher(x);     // MyBatis
                    if (ns.find()) {
                        var st = java.util.regex.Pattern.compile("<(select|insert|update|delete)\\s[^>]*?\\bid\\s*=\\s*\"([^\"]+)\"").matcher(x);
                        while (st.find()) project.sql.put(ns.group(1) + "#" + st.group(2), st.group(1).equals("select") ? "READ" : "WRITE");
                    }
                }
            }
        }
        if (kotlin > 0) project.warnings.add(kotlin + " Kotlin/Groovy files are not read.");
        if (bpmn > 0) project.warnings.add(bpmn + " BPMN files are not read, so process-driven flows are missing.");
        if (xml > 0) project.warnings.add(xml + " Spring XML bean files are not read, so wiring may be incomplete.");
    }

    // ---- helpers -------------------------------------------------------------------------------------------
    private String typeId(TypeElement t) { return elements.getBinaryName(t).toString(); }
    private String methodId(ExecutableElement m) {
        String ps = m.getParameters().stream().map(p -> types.erasure(p.asType()).toString()
                .replaceAll("@\\S+ ", "")).map(x -> x.substring(x.lastIndexOf('.') + 1)).collect(Collectors.joining(","));
        return typeId((TypeElement) m.getEnclosingElement()) + "#" + m.getSimpleName() + "(" + ps + ")";
    }
    static String sha(String s) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(s.replaceAll("\\s+", " ").getBytes(StandardCharsets.UTF_8))).substring(0, 16);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    static String oneLine(String s, int max) {
        s = s.replaceAll("\\s+", " ").trim();
        return s.length() > max ? s.substring(0, max - 1) + "…" : s;
    }
    static String simple(String typeText) {
        String s = typeText.replaceAll("<.*", "").replaceAll("@\\S+\\s+", "").trim();
        return s.substring(s.lastIndexOf('.') + 1);
    }

    /** Shared base: positions, annotations and constant evaluation. */
    private abstract class Base extends TreePathScanner<Void, Void> {
        final CompilationUnitTree unit; final SourcePositions pos = trees.getSourcePositions();
        final String file, text; final Map<String, String> imports = new HashMap<>();
        Base(CompilationUnitTree u) {
            unit = u;
            file = repo.relativize(Path.of(u.getSourceFile().toUri())).toString().replace('\\', '/');
            try { text = u.getSourceFile().getCharContent(true).toString(); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            starts = IntStream.concat(IntStream.of(0), IntStream.range(0, text.length()).filter(i -> text.charAt(i) == '\n').map(i -> i + 1)).toArray();
            for (int i = text.indexOf(Lombok.START); i >= 0; i = text.indexOf(Lombok.START, i + 1)) added.put(i, text.indexOf(Lombok.END, i));
            for (ImportTree i : u.getImports()) { String q = i.getQualifiedIdentifier().toString(); imports.put(q.substring(q.lastIndexOf('.') + 1), q); }
        }
        private final TreeMap<Integer, Integer> added = new TreeMap<>();        // what Lombok.declare put in
        @Override public Void scan(Tree t, Void x) {
            if (!added.isEmpty() && (t instanceof MethodTree || t instanceof ClassTree)) {
                int p = (int) pos.getStartPosition(unit, t); var in = added.floorEntry(p);
                if (in != null && p < in.getValue()) { if (t instanceof MethodTree && el(t) instanceof ExecutableElement e) lombokMethods.add(methodId(e)); return null; }
            }
            return super.scan(t, x);
        }
        // The compiler discards its own line table after analysis, so keep one here
        private int[] starts;
        private int lineAt(long p) { int i = Arrays.binarySearch(starts, (int) p); return i >= 0 ? i + 1 : -i - 1; }
        int line(Tree t) { long p = pos.getStartPosition(unit, t); return p < 0 ? 0 : lineAt(p); }
        int endLine(Tree t) { long p = pos.getEndPosition(unit, t); return p < 0 ? line(t) : lineAt(p); }
        String src(Tree t) {
            long a = pos.getStartPosition(unit, t), b = pos.getEndPosition(unit, t); if (a < 0 || b < a) return t.toString();
            if (added.isEmpty() || added.ceilingKey((int) a) == null || added.ceilingKey((int) a) >= b) return text.substring((int) a, (int) b);
            StringBuilder s = new StringBuilder(); int from = (int) a;                                  // without what Lombok.declare put in
            for (var e : added.subMap((int) a, (int) b).entrySet()) { s.append(text, from, e.getKey()); from = e.getValue() + Lombok.END.length(); }
            return s.append(text, from, (int) b).toString();
        }
        /** The compiler only needs the node and the class around it. trees.getPath would search the whole file for every call: minutes for a 10 MB generated file. */
        TreePath path(Tree t) { return new TreePath(getCurrentPath() != null ? getCurrentPath() : new TreePath(unit), t); }
        Element el(Tree t) { return t == null ? null : trees.getElement(path(t)); }

        /** Annotations as Spring sees them: a project annotation such as @AfterStartUp also counts as the @EventListener on it. */
        List<Ann> anns(ModifiersTree m) {
            List<Ann> out = new ArrayList<>(); for (Ann a : written(m)) { out.add(a); inherit(a, out, new HashSet<>(Set.of(a.name()))); }
            return out;
        }
        private void inherit(Ann a, List<Ann> out, Set<String> seen) {
            Composed c = composed.get(a.name()); if (c == null) return;
            for (Ann in : c.by().written(c.tree().getModifiers())) {
                if (!seen.add(in.name())) continue;
                Map<String, List<String>> args = new LinkedHashMap<>(in.args());
                for (Tree t : c.tree().getMembers()) if (t instanceof MethodTree attr) for (Ann alias : c.by().written(attr.getModifiers())) {
                    if (!alias.name().equals("AliasFor") || alias.first("annotation") == null || !simple(alias.first("annotation").replaceAll("\\.class$", "")).equals(in.name())) continue;
                    List<String> v = a.args().getOrDefault(attr.getName().toString(), attr.getDefaultValue() instanceof ExpressionTree d ? c.by().values(d) : List.of());
                    if (!v.isEmpty()) args.put(alias.first("attribute", "value") != null ? alias.first("attribute", "value") : attr.getName().toString(), v);
                }
                Ann full = new Ann(in.name(), args); out.add(full); inherit(full, out, seen);
            }
        }
        List<Ann> written(ModifiersTree m) {
            List<Ann> out = new ArrayList<>();
            for (AnnotationTree a : m.getAnnotations()) {
                Map<String, List<String>> args = new LinkedHashMap<>();
                for (ExpressionTree e : a.getArguments()) {
                    if (e instanceof AssignmentTree as) args.put(as.getVariable().toString(), values(as.getExpression()));
                    else args.put("value", values(e));
                }
                out.add(new Ann(simple(a.getAnnotationType().toString()), args));
            }
            return out;
        }
        List<String> values(ExpressionTree e) {
            if (e instanceof NewArrayTree n && n.getInitializers() != null)
                return n.getInitializers().stream().map(this::value).toList();
            return List.of(value(e));
        }
        String value(ExpressionTree e) { String c = constant(e); return c != null ? c : src(e); }
        String constant(ExpressionTree e) {
            if (e instanceof LiteralTree l) return String.valueOf(l.getValue());
            if (e instanceof ParenthesizedTree p) return constant(p.getExpression());
            if (e instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
                String x = constant(b.getLeftOperand()), y = constant(b.getRightOperand());
                return x == null || y == null ? null : x + y;
            }
            if (e instanceof IdentifierTree || e instanceof MemberSelectTree) {
                if (el(e) instanceof VariableElement v && v.getConstantValue() != null) return v.getConstantValue().toString();
                String s = e.toString(); return constants.get(s.substring(s.lastIndexOf('.') + 1));
            }
            return null;
        }
    }

    /** Pass 0: constants and method names, needed before anything else is interpreted. */
    private final class Names extends Base {
        Names(CompilationUnitTree u) { super(u); }
        @Override public Void visitClass(ClassTree c, Void x) {
            if (c.getKind() == Tree.Kind.ANNOTATION_TYPE) composed.putIfAbsent(c.getSimpleName().toString(), new Composed(this, c));
            return super.visitClass(c, x);
        }
        @Override public Void visitVariable(VariableTree v, Void x) {
            if (v.getModifiers().getFlags().containsAll(Set.of(Modifier.STATIC, Modifier.FINAL)) && v.getInitializer() instanceof LiteralTree l
                    && l.getValue() instanceof String s) constants.putIfAbsent(v.getName().toString(), s);
            return super.visitVariable(v, x);
        }
        @Override public Void visitMethod(MethodTree m, Void x) {
            methodNames.merge(m.getName() + "/" + m.getParameters().size(), 1, Integer::sum);
            if (m.getReturnType() != null && m.getBody() != null && neverReturns(m.getBody()) && el(m) instanceof ExecutableElement e) alwaysThrows.add(methodId(e));
            return super.visitMethod(m, x);
        }
        /** The body ends in a throw and has no return, so calling the method is the same as throwing. */
        private boolean neverReturns(BlockTree b) {
            var s = b.getStatements();
            if (s.isEmpty() || !(s.get(s.size() - 1) instanceof ThrowTree)) return false;
            boolean[] returns = {false};
            new TreeScanner<Void, Void>() {
                @Override public Void visitReturn(ReturnTree r, Void x) { returns[0] = true; return null; }
                @Override public Void visitLambdaExpression(LambdaExpressionTree l, Void x) { return null; }
                @Override public Void visitClass(ClassTree c, Void x) { return null; }
            }.scan(b, null);
            return !returns[0];
        }
        @Override public Void visitImport(ImportTree i, Void x) {
            String q = i.getQualifiedIdentifier().toString();
            for (String w : rules.set("warn.imports")) if (q.startsWith(w + "."))
                project.warnings.add("Found " + w + ", which the current rules do not cover. Flows that depend on it may be missing.");
            if (q.startsWith("lombok.")) project.warnings.add("Lombok is used. Generated getters, setters, builders and loggers are recognised by name; other Lombok features are not.");
            return null;
        }
    }

    /** Pass 1: types and methods. */
    private final class Declarations extends Base {
        Declarations(CompilationUnitTree u) { super(u); }
        @Override public Void visitClass(ClassTree c, Void x) {
            if (trees.getElement(getCurrentPath()) instanceof TypeElement te) {
                Type t = new Type();
                t.id = typeId(te); t.simple = te.getSimpleName().isEmpty() ? t.id.substring(t.id.lastIndexOf('.') + 1) : te.getSimpleName().toString();
                t.proto = proto(file); t.file = file; t.start = line(c); t.end = endLine(c); t.kind = te.getKind().name(); t.hash = sha(src(c));
                t.isAbstract = te.getKind().isInterface() || te.getModifiers().contains(Modifier.ABSTRACT);
                t.anns.addAll(anns(c.getModifiers())); t.builder = t.ann(BUILDER) != null;
                List<Tree> declared = new ArrayList<>(c.getImplementsClause()); if (c.getExtendsClause() != null) declared.add(c.getExtendsClause());
                for (Tree s : declared) {
                    String n = simple(s.toString());
                    t.supers.add(n);
                    if (rules.set("exit.db.supertypes").contains(n) && s instanceof ParameterizedTypeTree p && !p.getTypeArguments().isEmpty())
                        t.entity = simple(p.getTypeArguments().get(0).toString());
                }
                collectSupers(te.asType(), t.supers, new HashSet<>());
                t.mapstruct = imports.values().stream().anyMatch(q -> q.startsWith("org.mapstruct"));
                Ann bean = t.ann(rules.set("bean"));
                t.bean = bean != null;
                t.beanName = bean != null && bean.first("value", "name") != null ? bean.first("value", "name") : decap(t.simple);
                t.primary = t.ann(Set.of("Primary")) != null;
                Ann table = t.ann(Set.of("Table"));
                if (t.ann(Set.of("Entity", "Document")) != null) t.table = table != null && table.first("name", "value") != null ? table.first("name", "value") : t.simple;
                project.types.put(t.id, t); typeElements.put(t.id, te);

                Method init = null;
                for (Tree m : c.getMembers()) {
                    if (m instanceof VariableTree v) {
                        for (Ann a : written(v.getModifiers())) if (Set.of("NotNull", "NotBlank", "NotEmpty", "Size", "Min", "Max", "Pattern", "Email", "Positive",
                                "PositiveOrZero", "Negative", "Digits", "Past", "PastOrPresent", "Future", "FutureOrPresent", "DecimalMin", "DecimalMax").contains(a.name())) {
                            String fid = t.id + "#" + v.getName(), source = src(v);
                            project.fields.put(fid, new Field(fid, t.id, v.getName().toString(), file, line(v), endLine(v), sha(source), source));
                            t.constraints.add(new Signal("VALIDATION", v.getName() + " " + a.name() + (a.args().isEmpty() ? "" : " " + a.args()), line(v)));
                        }
                    }
                    if (((m instanceof VariableTree v && v.getInitializer() != null) || m instanceof BlockTree) && init == null) {
                        init = new Method(); init.id = t.id + "#<init-fields>()"; init.type = t.id; init.name = "<init-fields>"; init.file = file;
                        init.start = t.start; init.end = t.start; init.init = true; init.hash = ""; init.source = ""; init.returns = "";
                        project.methods.put(init.id, init);
                    }
                }
            }
            return super.visitClass(c, x);
        }
        private String decap(String s) { return s.length() > 1 && Character.isUpperCase(s.charAt(1)) ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1); }

        @Override public Void visitMethod(MethodTree m, Void x) {
            if (trees.getElement(getCurrentPath()) instanceof ExecutableElement e && pos.getEndPosition(unit, m) > 0 && m.getName() != null
                    && !(m.getReturnType() == null && line(m) == line(getCurrentPath().getParentPath().getLeaf()) && m.getParameters().isEmpty()
                         && !src(m).contains("("))) {
                Method r = new Method();
                r.id = methodId(e); r.type = typeId((TypeElement) e.getEnclosingElement()); r.name = m.getName().toString(); r.file = file;
                r.start = line(m); r.end = endLine(m); r.source = src(m); r.hash = sha(r.source);
                r.returns = m.getReturnType() == null ? "" : m.getReturnType().toString();
                r.ctor = e.getKind() == ElementKind.CONSTRUCTOR; r.isStatic = e.getModifiers().contains(Modifier.STATIC);
                r.isAbstract = m.getBody() == null; r.accessor = accessor(m);
                r.isMain = r.isStatic && r.name.equals("main");
                r.anns.addAll(anns(m.getModifiers()));
                if (r.ann(BUILDER) != null) project.types.get(r.type).builder = true;                  // @Builder on a constructor
                for (VariableTree p : m.getParameters()) {
                    String t = simple(String.valueOf(p.getType())); r.paramTypes.add(t);
                    for (Ann a : written(p.getModifiers())) if (a.name().equals("Valid") || a.name().equals("Validated")) r.validParams.add(t);
                }
                Ann sec = r.ann(Set.of("PreAuthorize", "Secured", "RolesAllowed"));
                if (sec != null) r.signals.add(new Signal("SECURITY", sec.name() + " " + sec.args(), m.getModifiers().getAnnotations().stream().filter(a -> simple(a.getAnnotationType().toString()).equals(sec.name())).findFirst().map(this::line).orElse(r.start)));
                project.methods.put(r.id, r);
            }
            return super.visitMethod(m, x);
        }
        private boolean accessor(MethodTree m) {
            if (m.getBody() == null || m.getBody().getStatements().size() != 1) return false;
            StatementTree s = m.getBody().getStatements().get(0);
            if (s instanceof ReturnTree r && m.getParameters().isEmpty())
                return r.getExpression() instanceof IdentifierTree || r.getExpression() instanceof MemberSelectTree;
            return s instanceof ExpressionStatementTree e && e.getExpression() instanceof AssignmentTree a
                    && m.getParameters().size() == 1 && a.getExpression() instanceof IdentifierTree;
        }
    }
    private boolean isProject(String qualified) {
        if (qualified == null) return true;                       // no import: same package or java.lang
        for (String p : packages) if (qualified.startsWith(p + ".")) return true;
        return false;
    }
    private void collectSupers(TypeMirror t, Set<String> out, Set<String> seen) {
        for (TypeMirror s : types.directSupertypes(t)) if (s instanceof DeclaredType d && seen.add(d.toString())) {
            String n = d.asElement().getSimpleName().toString();
            if (!n.equals("Object")) out.add(n);
            collectSupers(s, out, seen);
        }
    }

    /** Works out, for every overridable method, which project classes can supply the body. */
    private void dispatch() {
        Set<String> objectMethods = Set.of("toString", "equals", "hashCode");
        for (var en : typeElements.entrySet()) {
            Type t = project.types.get(en.getKey()); TypeElement te = en.getValue(); if (t.proto) continue;
            Set<TypeElement> supers = new LinkedHashSet<>(); allSupers(te.asType(), supers);
            Map<String, List<ExecutableElement>> members = new HashMap<>();                           // by name and parameter count: the full check is slow
            for (ExecutableElement m : ElementFilter.methodsIn(elements.getAllMembers(te))) members.computeIfAbsent(m.getSimpleName() + "/" + m.getParameters().size(), k -> new ArrayList<>()).add(m);
            for (TypeElement s : supers) {
                boolean inProject = project.types.containsKey(typeId(s)) && !project.types.get(typeId(s)).proto;
                for (ExecutableElement sm : ElementFilter.methodsIn(s.getEnclosedElements())) {
                    if (sm.getModifiers().contains(Modifier.STATIC) || sm.getModifiers().contains(Modifier.PRIVATE)) continue;
                    for (ExecutableElement m : members.getOrDefault(sm.getSimpleName() + "/" + sm.getParameters().size(), List.of())) {
                        if (m.equals(sm) || !elements.overrides(m, sm, te)) continue;
                        Method impl = project.methods.get(methodId(m));
                        if (impl == null) continue;
                        if (inProject && !t.isAbstract && !impl.isAbstract)
                            project.impls.computeIfAbsent(methodId(sm), k -> new ArrayList<>()).add(new Impl(t.id, impl.id));
                        else if (!inProject && !objectMethods.contains(impl.name)) impl.callback = true;
                    }
                }
            }
        }
        for (var en : typeElements.entrySet()) {
            if (project.types.get(en.getKey()).isAbstract && en.getValue().getKind().isInterface()) continue;
            Set<TypeElement> supers = new LinkedHashSet<>(); allSupers(en.getValue().asType(), supers);
            for (TypeElement s : supers) if (project.types.containsKey(typeId(s))) for (ExecutableElement sm : ElementFilter.methodsIn(s.getEnclosedElements()))
                if (sm.getModifiers().contains(Modifier.ABSTRACT) && lombokField(en.getValue(), sm.getSimpleName().toString(), sm.getParameters().size()) != null) project.lombokImpls.add(methodId(sm));
        }
        // Code nobody wrote by hand: @Generated classes and MyBatis Generator's criteria builders
        for (Type t : project.types.values()) {
            String outer = t.id.replaceAll("\\$.*", "");
            t.generated = t.proto || t.ann(Set.of("Generated")) != null || project.types.containsKey(outer + "$GeneratedCriteria");
        }
        // @Override with no visible parent: the parent is in a library that is not on the classpath
        Set<String> overriding = new HashSet<>();
        project.impls.values().forEach(l -> l.forEach(i -> overriding.add(i.method())));
        for (Method m : project.methods.values())
            if (m.ann(Set.of("Override")) != null && !overriding.contains(m.id) && !objectMethods.contains(m.name)
                    && !project.types.get(m.type).isAbstract) m.callback = true;
        // @Override is optional. Where the author never wrote it, a public method may still come from a library interface that is not on the classpath
        Map<String, List<Method>> byType = project.methods.values().stream().collect(Collectors.groupingBy(m -> m.type));
        for (var en : typeElements.entrySet()) {
            Type t = project.types.get(en.getKey()); List<Method> own = byType.getOrDefault(t.id, List.of());
            if (t.isAbstract || t.proto || en.getValue().getInterfaces().stream().noneMatch(i -> i.getKind() == TypeKind.ERROR) || own.stream().anyMatch(m -> m.ann(Set.of("Override")) != null && !objectMethods.contains(m.name))) continue;
            for (ExecutableElement e : ElementFilter.methodsIn(en.getValue().getEnclosedElements())) {
                Method m = project.methods.get(methodId(e));
                if (m != null && e.getModifiers().contains(Modifier.PUBLIC) && !m.isStatic && !m.accessor && !overriding.contains(m.id) && !objectMethods.contains(m.name)) m.unseen = true;
            }
        }
    }
    /** The field behind a getter or setter that Lombok generates for this type or one of its parents, or null. */
    private VariableElement lombokField(TypeElement type, String name, int argc) {
        String prop = name.matches("(get|set)[A-Z].*") ? name.substring(3) : name.matches("is[A-Z].*") ? name.substring(2) : null;
        boolean set = name.startsWith("set"); if (prop == null || argc != (set ? 1 : 0)) return null;
        Set<TypeElement> all = new LinkedHashSet<>(List.of(type)); allSupers(type.asType(), all);          // a parent's private fields are not members, but their getters are inherited
        for (TypeElement t : all) {
            Type owner = project.types.get(typeId(t)); if (owner == null) continue;
            for (VariableElement f : ElementFilter.fieldsIn(t.getEnclosedElements())) {
                String n = f.getSimpleName().toString();
                if (!n.equalsIgnoreCase(prop) && !n.equalsIgnoreCase("is" + prop)) continue;
                Set<String> on = new HashSet<>(Set.of("Data", set ? "Setter" : "Getter")); if (!set) on.add("Value");
                if (owner.ann(on) != null || f.getAnnotationMirrors().stream().anyMatch(a -> on.contains(a.getAnnotationType().asElement().getSimpleName().toString()))
                        || trees.getTree(f) instanceof VariableTree v && v.getModifiers().getAnnotations().stream().anyMatch(a -> on.contains(simple(a.getAnnotationType().toString())))) return f;
            }
        }
        return null;
    }
    private void allSupers(TypeMirror t, Set<TypeElement> out) {
        for (TypeMirror s : types.directSupertypes(t))
            if (s.getKind() == TypeKind.DECLARED && ((DeclaredType) s).asElement() instanceof TypeElement e && !e.getQualifiedName().contentEquals("java.lang.Object") && out.add(e))
                allSupers(s, out);
    }

    /** Pass 2: calls and business signals inside method bodies. */
    private final class Calls extends Base {
        private final Deque<Method> stack = new ArrayDeque<>();
        private final Map<Tree, TypeMirror> generated = new IdentityHashMap<>();   // result types of Lombok-generated getters
        private final Set<Tree> library = Collections.newSetFromMap(new IdentityHashMap<>());
        Calls(CompilationUnitTree u) { super(u); }

        @Override public Void visitClass(ClassTree c, Void x) {
            Element e = trees.getElement(getCurrentPath());
            Method init = e instanceof TypeElement te ? project.methods.get(typeId(te) + "#<init-fields>()") : null;
            if (init != null) stack.push(init);
            super.visitClass(c, x);
            if (init != null) stack.pop();
            return null;
        }
        @Override public Void visitMethod(MethodTree m, Void x) {
            Method r = trees.getElement(getCurrentPath()) instanceof ExecutableElement e ? project.methods.get(methodId(e)) : null;
            if (r == null) return super.visitMethod(m, x);
            builderVars.clear(); stack.push(r); super.visitMethod(m, x); stack.pop(); return null;
        }
        @Override public Void visitIdentifier(IdentifierTree i, Void x) { touch(); return super.visitIdentifier(i, x); }
        @Override public Void visitMemberSelect(MemberSelectTree s, Void x) { touch(); return super.visitMemberSelect(s, x); }
        /** Using a constant makes Java run the code that sets up its class. */
        private void touch() {
            Method cur = stack.peek();
            if (cur != null && trees.getElement(getCurrentPath()) instanceof VariableElement v && v.getModifiers().contains(Modifier.STATIC) && v.getEnclosingElement() instanceof TypeElement te
                    && project.types.containsKey(typeId(te))) cur.touches.add(typeId(te));
        }
        @Override public Void visitVariable(VariableTree v, Void x) {
            super.visitVariable(v, x);
            if (v.getType() != null && builderType(v.getType()) || v.getInitializer() instanceof MethodInvocationTree i && builder(i)
                    && !(i.getMethodSelect() instanceof MemberSelectTree b && b.getIdentifier().contentEquals("build"))) builderVars.add(v.getName().toString());
            return null;
        }
        @Override public Void visitMethodInvocation(MethodInvocationTree i, Void x) {
            ExpressionTree sel = i.getMethodSelect();
            super.visitMethodInvocation(i, x);                      // inner receivers first, so chains classify correctly
            ExpressionTree recv = sel instanceof MemberSelectTree ms ? ms.getExpression() : null;
            String name = sel instanceof MemberSelectTree ms ? ms.getIdentifier().toString() : sel.toString();
            record(i, name, recv, el(i), i.getArguments());
            guard(i, name, recv);
            return null;
        }
        @Override public Void visitMemberReference(MemberReferenceTree r, Void x) {
            super.visitMemberReference(r, x); implemented(r);
            record(r, r.getName().toString(), r.getQualifierExpression(), el(r), List.of()); return null;
        }
        @Override public Void visitNewClass(NewClassTree n, Void x) {
            super.visitNewClass(n, x);
            Method cur = stack.peek(); if (cur == null) return null;
            Element e = el(n);
            if (e instanceof ExecutableElement c && c.getEnclosingElement() instanceof TypeElement te) {
                String type = typeId(te);
                if (project.types.containsKey(type)) {
                    project.callsCertain++;
                    cur.creates.add(type);
                    for (String to : List.of(methodId(c), type + "#<init-fields>()")) if (project.methods.containsKey(to))
                        cur.calls.add(new Call(to, type, "<init>", type, null, null, null, Sure.CERTAIN, "constructor", line(n)));
                } else project.callsCertain++;
            } else if (el(n.getIdentifier()) instanceof TypeElement te && project.types.containsKey(typeId(te))) {
                project.callsCertain++; cur.creates.add(typeId(te));       // constructor generated by Lombok
            }
            return null;
        }

        /** The compiler can fail on a call into code it could not load. That call becomes a visible gap; the rest of the index goes on. */
        private void record(Tree at, String name, ExpressionTree recv, Element target, List<? extends ExpressionTree> args) {
            Method cur = stack.peek(); int calls = cur == null ? 0 : cur.calls.size();
            try { resolve(at, name, recv, target, args); }
            catch (RuntimeException e) {
                if (cur == null || cur.calls.size() > calls) return;
                project.callsUnresolved++; project.unresolved.add(file + ":" + line(at) + "  " + oneLine(src(at), 100)); project.failed++;
                cur.calls.add(new Call("?:" + oneLine(src(at), 80), null, name, null, null, null, null, Sure.UNRESOLVED, "capmap failed on this call: " + e, line(at)));
            }
        }
        private void resolve(Tree at, String name, ExpressionTree recv, Element target, List<? extends ExpressionTree> args) {
            Method cur = stack.peek(); if (cur == null) return;
            if (target instanceof ExecutableElement ex && !(ex.getEnclosingElement() instanceof TypeElement && !typeId((TypeElement) ex.getEnclosingElement()).isEmpty())) {
                project.callsCertain++; return;                       // array constructor such as String[]::new
            }
            if (name.equals("super") || name.equals("this")) {
                if (target instanceof ExecutableElement c && project.methods.containsKey(methodId(c)))
                    cur.calls.add(new Call(methodId(c), typeId((TypeElement) c.getEnclosingElement()), "<init>", null, null, null, null, Sure.CERTAIN, "constructor", line(at)));
                return;
            }
            TypeMirror rt = recv == null ? null : trees.getTypeMirror(path(recv));
            String recvId = null, recvSimple = null;
            boolean viaLombok = recv != null && generated.containsKey(recv); if (viaLombok) rt = generated.get(recv);
            if (rt instanceof TypeVariable tv) rt = tv.getUpperBound();
            if (rt instanceof DeclaredType d && d.asElement() instanceof TypeElement te) {
                recvSimple = te.getSimpleName().toString();
                recvId = rt.getKind() == TypeKind.ERROR ? null : typeId(te);
            }
            if (recv == null && target instanceof ExecutableElement) { recvId = cur.type; recvSimple = project.types.get(cur.type).simple; }
            if (recvSimple == null || recvSimple.isEmpty() || rt != null && rt.getKind() == TypeKind.ERROR) recvSimple = declaredType(recv, recvSimple);

            String on = target instanceof ExecutableElement m && !m.getModifiers().contains(Modifier.STATIC) && inside(cur.type, m) ? recv == null || recv.toString().equals("this") ? "this" : recv.toString().equals("super") ? "super" : null : null;
            String via = null, qualifier = null;
            if (recv != null && el(recv) instanceof VariableElement v && v.getKind() == ElementKind.FIELD) { via = v.getSimpleName().toString(); qualifier = qualifier(v); }
            String arg0 = args.isEmpty() ? null : argument(args.get(0));

            Sure sure; String to, why, owner = null;
            List<ExecutableElement> same = recvId != null || recv == null ? byName(recv == null ? cur.type : recvId, name, args.size()) : List.of();
            if (same.size() > 1) {
                boolean guessed = !(target instanceof ExecutableElement) || args.stream().anyMatch(a -> typeOf(a, false) == null);     // with an unknown argument the compiler just takes the first overload
                if (guessed) { List<ExecutableElement> fit = same.stream().filter(o -> fits(o, args)).toList(); if (!fit.isEmpty()) same = fit; if (same.size() == 1) target = same.get(0); }
                else same = List.of();
            }
            if (same.size() > 1) {                                  // the compiler could not choose between overloads, so any of them may run
                project.callsPossible++;
                for (ExecutableElement o : same) cur.calls.add(new Call(methodId(o), typeId((TypeElement) o.getEnclosingElement()), name, recvId != null ? recvId : cur.type, via, qualifier, arg0, Sure.POSSIBLE, "one of " + same.size() + " overloads", line(at)));
                if (same.stream().map(o -> types.erasure(o.getReturnType()).toString()).distinct().count() == 1) generated.put(at, same.get(0).getReturnType());
                return;
            }
            if (target instanceof ExecutableElement m) {
                if (same.size() == 1) generated.put(at, m.getReturnType());
                owner = typeId((TypeElement) m.getEnclosingElement()); to = methodId(m); sure = Sure.CERTAIN; why = "resolved";
                project.callsCertain++;
                if (lombokMethods.contains(to)) return;
                if (!project.methods.containsKey(to)) {
                    if (recvId == null || !project.types.containsKey(recvId)) {
                        String os = ((TypeElement) m.getEnclosingElement()).getSimpleName().toString();
                        if (!interesting(os, name) && !interesting(recvSimple, name)) return;      // plain library call: resolved and irrelevant
                        if (!interesting(recvSimple, name)) recvSimple = os;
                    }
                    to = "lib:" + recvSimple + "#" + name;
                }
            } else {
                ExecutableElement named = same.isEmpty() ? null : same.get(0);
                String local = named == null ? null : methodId(named);
                if (named != null) generated.put(at, named.getReturnType());
                if (viaLombok && recvId != null && !project.types.containsKey(recvId) && !interesting(recvSimple, name)) {    // e.g. order.getAmount().equals(..)
                    project.callsCertain++;
                    ElementFilter.methodsIn(elements.getAllMembers(elements.getTypeElement(recvId.replace('$', '.')))).stream()
                            .filter(q -> q.getSimpleName().contentEquals(name) && q.getParameters().size() == args.size()).findFirst()
                            .ifPresent(q -> generated.put(at, generated.get(recv) instanceof DeclaredType d && types.asMemberOf(d, q) instanceof ExecutableType et ? et.getReturnType() : q.getReturnType()));
                    return;
                }
                String rtype = recv == null ? cur.type : recvId;
                if (local == null && lombok(at, name, args.size(), rtype, recv)) { project.callsCertain++; return; }
                boolean libParent = rtype != null && project.types.containsKey(rtype) && project.types.get(rtype).supers.stream().anyMatch(s -> !known(s));
                if (local != null && viaLombok) { to = local; sure = Sure.CERTAIN; why = "resolved through a Lombok getter"; project.callsCertain++; }
                else if (local != null) { to = local; sure = Sure.POSSIBLE; why = "matched by name and argument count"; project.callsPossible++; }
                else if (libParent) { to = "lib:" + project.types.get(rtype).simple + "#" + name; recvSimple = project.types.get(rtype).simple; recvId = rtype;
                    sure = Sure.POSSIBLE; why = "inherited from a library that is not on the classpath"; project.callsPossible++; }
                else if (isLibrary(recv, recvSimple, name) && (recv == null || !(recvSimple == null && methodNames.containsKey(name + "/" + args.size())))) {
                    library.add(at); project.callsLibraryMissing++;
                    if (!interesting(recvSimple, name)) return;
                    to = "lib:" + recvSimple + "#" + name; sure = Sure.POSSIBLE; why = "library not on the classpath";
                } else { to = "?:" + oneLine(src(at), 80); sure = Sure.UNRESOLVED; why = "target unknown"; project.callsUnresolved++;
                    project.unresolved.add(file + ":" + line(at) + "  " + oneLine(src(at), 100)); }
            }
            cur.calls.add(new Call(to, owner, name, recvId != null ? recvId : recvSimple, via, qualifier, arg0, sure, why, line(at), on));
        }
        /** The method belongs to this class or a parent, not to a class around it. */
        private boolean inside(String type, ExecutableElement m) {
            TypeElement te = typeElements.get(type), owner = m.getEnclosingElement() instanceof TypeElement o ? o : null;
            return te != null && owner != null && (owner.equals(te) || types.isSubtype(types.erasure(te.asType()), types.erasure(owner.asType())));
        }
        /** Getters, setters, builders and loggers Lombok writes at compile time. */
        private boolean lombok(Tree at, String name, int argc, String type, ExpressionTree recv) {
            Type cur = project.types.get(stack.peek().type);
            if (recv instanceof IdentifierTree id && id.getName().contentEquals("log"))
                for (String o = cur.id; o != null; o = o.contains("$") ? o.substring(0, o.lastIndexOf('$')) : null)          // also inside an anonymous class
                    if (project.types.containsKey(o) && project.types.get(o).ann(Set.of("Slf4j", "Log4j2", "Log", "CommonsLog", "Log4j", "XSlf4j", "JBossLog", "Flogger")) != null) return true;
            if (recv != null && builder(recv)) { library.add(at); return true; }
            Type t = type == null ? null : project.types.get(type); if (t == null) return false;
            if (name.equals("builder") && argc == 0 && t.builder) { builders.add(at); return true; }
            if (name.equals("toBuilder") && t.builder) { builders.add(at); return true; }
            VariableElement f = lombokField(typeElements.get(type), name, argc);
            if (f == null) return false;
            if (!name.startsWith("set")) generated.put(at, f.asType());
            return true;
        }
        private final Set<String> builderVars = new HashSet<>();            // variables that hold a builder Lombok writes
        private boolean builderType(Tree t) {
            String n = simple(String.valueOf(t)); if (!n.endsWith("Builder")) return false;
            String of = n.substring(0, n.length() - 7); return project.types.values().stream().anyMatch(x -> x.builder && x.simple.equals(of));
        }
        private final Set<Tree> builders = Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean builder(ExpressionTree r) {
            while (true) {
                if (builders.contains(r)) return true;
                if (r instanceof IdentifierTree id) return builderVars.contains(id.getName().toString());
                if (r instanceof MethodInvocationTree i) r = i.getMethodSelect(); else if (r instanceof MemberSelectTree m) r = m.getExpression(); else return false;
            }
        }
        private boolean interesting(String type, String name) {
            return type != null && Stream.of("db", "event", "http", "cache", "storage", "process").anyMatch(k -> rules.matchesCall("exit." + k + ".calls", type, name));
        }
        private boolean known(String simple) {
            return project.types.values().stream().anyMatch(t -> t.simple.equals(simple)) || elements.getTypeElement("java.lang." + simple) != null
                    || typeElements.values().stream().anyMatch(t -> { Set<TypeElement> s = new HashSet<>(); allSupers(t.asType(), s);
                        return s.stream().anyMatch(q -> q.getSimpleName().contentEquals(simple)); });
        }
        private boolean isLibrary(ExpressionTree recv, String simple, String called) {
            if (recv == null) return called != null && imports.containsKey(called) && !isProject(imports.get(called));       // import static of a library method
            if (simple != null && imports.containsKey(simple)) return !isProject(imports.get(simple));
            ExpressionTree r = recv;
            while (r instanceof MethodInvocationTree || r instanceof MemberSelectTree || r instanceof ParenthesizedTree) {
                if (library.contains(r)) return true;
                r = r instanceof MethodInvocationTree i ? i.getMethodSelect() : r instanceof MemberSelectTree m ? m.getExpression() : ((ParenthesizedTree) r).getExpression();
            }
            if (r instanceof NewClassTree n) { String t = Extractor.simple(n.getIdentifier().toString()); return imports.containsKey(t) && !isProject(imports.get(t)); }
            return r instanceof IdentifierTree id && imports.containsKey(id.getName().toString()) && !isProject(imports.get(id.getName().toString()));
        }
        /** Falls back to the written type of a variable when the compiler could not load it. */
        private String declaredType(ExpressionTree recv, String known) {
            if (recv != null && el(recv) instanceof VariableElement v) {
                Tree d = trees.getTree(v);
                if (d instanceof VariableTree vt && vt.getType() != null) return Extractor.simple(vt.getType().toString());
                TypeMirror t = v.asType(); if (t.getKind() == TypeKind.ERROR) return Extractor.simple(t.toString());
            }
            if (recv instanceof IdentifierTree id && imports.containsKey(id.getName().toString())) return id.getName().toString();
            return known == null || known.isEmpty() || known.equals("<any>") ? null : known;
        }
        /** The type of an argument, or null if it is unknown. Lombok getters are unknown to the compiler but not to us. */
        private TypeMirror typeOf(Tree a, boolean lombok) {
            if (lombok && generated.containsKey(a)) return generated.get(a);
            TypeMirror t = trees.getTypeMirror(path(a));
            return t == null || t.getKind() == TypeKind.ERROR || t.getKind() == TypeKind.OTHER ? null : t;
        }
        private boolean fits(ExecutableElement m, List<? extends ExpressionTree> args) {
            for (int i = 0; i < args.size(); i++) {
                TypeMirror a = typeOf(args.get(i), true), p = m.getParameters().get(i).asType();
                if (a == null || a.getKind() == TypeKind.ERROR || a.getKind() == TypeKind.VOID || p.getKind() == TypeKind.ERROR || args.get(i) instanceof LambdaExpressionTree || args.get(i) instanceof MemberReferenceTree) continue;
                if (!types.isAssignable(types.erasure(a), types.erasure(p))) return false;
            }
            return true;
        }
        private List<ExecutableElement> byName(String type, String name, int argc) {
            if (type == null || !typeElements.containsKey(type)) return List.of();
            List<ExecutableElement> hit = new ArrayList<>();
            for (ExecutableElement m : ElementFilter.methodsIn(elements.getAllMembers(typeElements.get(type))))
                if (m.getSimpleName().contentEquals(name) && m.getParameters().size() == argc && project.methods.containsKey(methodId(m))) hit.add(m);
            return hit;
        }
        private String qualifier(VariableElement field) {
            String q = qualifierOn(trees.getTree(field)); if (q != null) return q;
            if (!(field.getEnclosingElement() instanceof TypeElement owner) || !project.types.containsKey(typeId(owner))) return null;    // a library's field; its class may not be on the classpath
            for (ExecutableElement c : ElementFilter.constructorsIn(owner.getEnclosedElements()))
                for (VariableElement p : c.getParameters())
                    if (types.isSameType(p.asType(), field.asType()) && p.getSimpleName().equals(field.getSimpleName())) {
                        q = qualifierOn(trees.getTree(p)); if (q != null) return q;
                    }
            return null;
        }
        private String qualifierOn(Tree t) {
            if (!(t instanceof VariableTree v)) return null;
            for (AnnotationTree a : v.getModifiers().getAnnotations()) {
                String n = Extractor.simple(a.getAnnotationType().toString());
                if ((n.equals("Qualifier") || n.equals("Named") || n.equals("Resource")) && !a.getArguments().isEmpty())
                    return a.getArguments().get(0).toString().replaceAll("^(value|name)\\s*=\\s*", "").replace("\"", "");
            }
            return null;
        }
        private String argument(ExpressionTree a) {
            String c = constant(a); if (c != null) return c;
            if (a instanceof NewClassTree n) return Extractor.simple(n.getIdentifier().toString());
            if (el(a) instanceof VariableElement v) {
                if (trees.getTree(v) instanceof VariableTree vt) for (AnnotationTree an : vt.getModifiers().getAnnotations())
                    if (Extractor.simple(an.getAnnotationType().toString()).equals("Value") && !an.getArguments().isEmpty())
                        return an.getArguments().get(0).toString().replaceAll("^value\\s*=\\s*", "").replace("\"", "");
                return Extractor.simple(v.asType().toString());
            }
            return oneLine(src(a), 60);
        }

        // ---- business signals ----
        @Override public Void visitIf(IfTree i, Void x) {
            Method cur = stack.peek();
            if (cur != null) {
                String cond = oneLine(src(i.getCondition()).replaceAll("^\\((.*)\\)$", "$1"), 200);
                String then = outcome(i.getThenStatement()), other = i.getElseStatement() instanceof IfTree ? null : outcome(i.getElseStatement());
                if (then != null) cur.signals.add(new Signal("RULE", "if " + cond + " -> " + then, line(i)));
                if (other != null) cur.signals.add(new Signal("RULE", "if NOT (" + cond + ") -> " + other, line(i.getElseStatement())));
            }
            return super.visitIf(i, x);
        }
        private boolean rejects(MethodInvocationTree m) { return el(m) instanceof ExecutableElement e && e.getEnclosingElement() instanceof TypeElement && alwaysThrows.contains(methodId(e)); }
        /** Checks written as a call: a helper that always throws, or a library guard such as Assert.notNull(x, "..."). */
        private void guard(MethodInvocationTree i, String name, ExpressionTree recv) {
            Method cur = stack.peek(); if (cur == null) return;
            String text = oneLine(src(i), 160);
            if (rejects(i)) { if (cur.signals.stream().noneMatch(g -> g.kind().equals("RULE") && g.text().endsWith("-> " + text))) cur.signals.add(new Signal("THROW", text, line(i))); }
            else if (recv != null && rules.matchesCall("guard.calls", Extractor.simple(recv.toString()), name)) cur.signals.add(new Signal("RULE", "require " + text, line(i)));
        }
        private String outcome(StatementTree s) {
            if (s == null) return null;
            List<StatementTree> body = new ArrayList<>(); if (s instanceof BlockTree b) body.addAll(b.getStatements()); else body.add(s);
            for (StatementTree t : body) {
                if (t instanceof ThrowTree th) return "throw " + oneLine(src(th.getExpression()).replaceFirst("^new ", ""), 160);
                if (t instanceof ExpressionStatementTree e && e.getExpression() instanceof MethodInvocationTree m
                        && (m.getMethodSelect().toString().matches(".*\\.reject(Value)?") || rejects(m)))
                    return oneLine(src(e.getExpression()), 160);
            }
            StatementTree last = body.isEmpty() ? null : body.get(body.size() - 1);
            return last instanceof ReturnTree r ? "return " + (r.getExpression() == null ? "" : oneLine(src(r.getExpression()), 100)) : null;
        }
        @Override public Void visitThrow(ThrowTree t, Void x) {
            String what = oneLine(src(t.getExpression()).replaceFirst("^new ", ""), 160);
            if (stack.peek() != null && stack.peek().signals.stream().noneMatch(g -> g.kind().equals("RULE") && g.text().endsWith("throw " + what)))   // already shown with its condition
                stack.peek().signals.add(new Signal("THROW", what, line(t)));
            return super.visitThrow(t, x);
        }
        /** Remembers which project interface a lambda or method reference stands for. */
        private void implemented(Tree t) {
            TypeMirror m = trees.getTypeMirror(path(t));
            if (m instanceof DeclaredType d && m.getKind() != TypeKind.ERROR && d.asElement() instanceof TypeElement te) project.lambdaTypes.add(typeId(te));
        }
        @Override public Void visitLambdaExpression(LambdaExpressionTree l, Void x) {
            implemented(l);
            if (stack.peek() != null && l.getParameters().isEmpty() && l.getBody() instanceof NewClassTree n && n.getIdentifier().toString().endsWith("Exception"))
                stack.peek().signals.add(new Signal("THROW", oneLine(src(n).replaceFirst("^new ", ""), 200), line(l)));
            return super.visitLambdaExpression(l, x);
        }
    }
}
