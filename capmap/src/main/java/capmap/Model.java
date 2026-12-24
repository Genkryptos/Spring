package capmap;

import java.util.*;

/** Plain data shared by the extractor, flow builder and store. */
final class Model {
    /** How sure we are that a call goes where we say it goes. */
    enum Sure { CERTAIN, POSSIBLE, UNRESOLVED;
        Sure and(Sure o) { return compareTo(o) >= 0 ? this : o; } }

    record Ann(String name, Map<String, List<String>> args) {
        String first(String... keys) {
            for (String k : keys) { var v = args.get(k); if (v != null && !v.isEmpty()) return v.get(0); }
            return null;
        }
        List<String> all(String... keys) {
            for (String k : keys) { var v = args.get(k); if (v != null && !v.isEmpty()) return v; }
            return List.of();
        }
    }
    record Signal(String kind, String text, int line) {}
    record Call(String to, String owner, String name, String receiver, String via, String qualifier,
                String arg0, Sure sure, String why, int line) {}
    record Edge(String from, String to, String type, Sure sure, String why, int line) {}

    static final class Type {
        String id, simple, file, kind, table, entity, beanName; int start, end;
        boolean isAbstract, bean, primary, mapstruct, generated; String hash;
        final List<Ann> anns = new ArrayList<>();
        final Set<String> supers = new LinkedHashSet<>();          // simple names, all levels
        final List<Signal> constraints = new ArrayList<>();
        Ann ann(Collection<String> names) { return find(anns, names); }
    }
    static final class Method {
        String id, type, name, file, hash, source, returns; int start, end;
        boolean isAbstract, isStatic, ctor, accessor, callback, init, isMain;
        final List<Ann> anns = new ArrayList<>();
        final List<String> paramTypes = new ArrayList<>();
        final List<String> validParams = new ArrayList<>();
        final List<Call> calls = new ArrayList<>();
        final List<Signal> signals = new ArrayList<>();
        final List<String> creates = new ArrayList<>();
        Ann ann(Collection<String> names) { return find(anns, names); }
        String label() { return type.substring(type.lastIndexOf('.') + 1) + "." + name; }
    }
    static Ann find(List<Ann> anns, Collection<String> names) {
        for (Ann a : anns) if (names.contains(a.name)) return a;
        return null;
    }
    /** A field with validation annotations. They live outside any method, so the field is what evidence points at. */
    record Field(String id, String type, String name, String file, int start, int end, String hash, String source) {}
    record Impl(String type, String method) {}

    static final class Project {
        final Map<String, Type> types = new TreeMap<>();
        final Map<String, Method> methods = new TreeMap<>();
        /** overridden method -> implementations that can run instead */
        final Map<String, List<Impl>> impls = new HashMap<>();
        /** MyBatis XML statements: "mapper type#method" -> READ or WRITE */
        final Map<String, String> sql = new HashMap<>();
        /** Methods that carry an entry annotation but whose class Spring never creates */
        final Map<String, String> notWired = new TreeMap<>();
        final Set<String> warnings = new TreeSet<>();
        final Map<String, Field> fields = new TreeMap<>();
        int secrets, files, callsCertain, callsPossible, callsLibraryMissing, callsUnresolved;
        final List<String> unresolved = new ArrayList<>();
    }
    /** core = on the main path, not only reached through an optional binder or a library callback */
    record Step(String method, int depth, Sure sure, String via, boolean core) {}
    record Exit(String kind, String op, String target, String method, int line, Sure sure) {}
    static final class Flow {
        String id; String kind, trigger, entry; Sure sure = Sure.CERTAIN;
        final List<Step> steps = new ArrayList<>();
        final List<Exit> exits = new ArrayList<>();
        final List<String> gaps = new ArrayList<>();
        final Set<String> triggers = new TreeSet<>();
    }
    private Model() {}
}
