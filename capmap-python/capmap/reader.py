"""Reads Python code without running it: every function, class and constant, what it uses, its rules and its exits."""
import ast, builtins, os, re, warnings
from core import Unit, Entry, sha, IGNORED

COMMON = {n for t in (str, bytes, list, dict, set, tuple, int, float) for n in dir(t)} | {"read", "write", "close", "readline", "readlines", "flush", "seek", "group", "groups", "match", "search", "info", "debug", "warning", "error", "exception", "critical", "log", "start", "run", "stop", "put", "send", "add_argument", "parse_args"}
PLAIN_BASES = {"object", "Exception", "BaseException", "ValueError", "RuntimeError", "TypeError", "KeyError", "OSError", "IOError", "abc.ABC", "enum.Enum", "enum.IntEnum", "enum.Flag", "enum.StrEnum", "typing.NamedTuple", "typing.TypedDict", "typing.Protocol", "typing.Generic", "dict", "list", "str", "int", "set", "tuple"}
FUNC = (ast.FunctionDef, ast.AsyncFunctionDef)


def text_hash(lines):
    """Spacing at the end of lines, empty lines and moving the code as a whole do not count. The same in every Python version."""
    kept = [l.rstrip() for l in lines if l.strip()]
    cut = min((len(l) - len(l.lstrip()) for l in kept), default=0)
    return sha("\n".join(l[cut:] for l in kept))[:16]


class Module:
    def __init__(self, name, file, tree, lines, package):
        self.name, self.file, self.tree, self.lines, self.package = name, file, tree, lines, package
        self.names, self.stars, self.types = {}, [], {}


class Klass:
    def __init__(self, id, module, node):
        self.id, self.module, self.node, self.methods, self.attrs, self.subs, self.line, self.calls = id, module, node, {}, {}, [], None, None


class Reader:
    def __init__(self, root, rules):
        self.root, self.rules = root, rules
        self.exits = [(re.compile(r["name"]), r["kind"], r["op"]) for r in rules["exits"]]
        self.command = re.compile(rules["commands"])
        self.modules, self.units, self.classes, self.entries = {}, {}, {}, []
        self.docs = set()                                                # lines of docstrings: they say what code should do, so they prove nothing
        self.warnings, self.nodes, self.by_method, self.seen_ext = [], {}, {}, set()
        self.calls = self.resolved = 0; self.known, self.prefixes, self.overrides = {}, set(), {}

    # ---- files ----
    def files(self):
        skip, tests = set(self.rules["skip_folders"]), set(self.rules["test_folders"])
        for d, dirs, names in os.walk(self.root):
            dirs[:] = sorted(x for x in dirs if not x.startswith(".") and x not in IGNORED and x not in skip and x not in tests
                             and not x.endswith(".egg-info") and not os.path.exists(os.path.join(d, x, "pyvenv.cfg")))
            for n in sorted(names):
                if n.endswith(".py") and not re.match(r"(test_.*|.*_test|conftest|setup)\.py$", n):
                    yield os.path.relpath(os.path.join(d, n), self.root).replace(os.sep, "/")

    def read(self):
        failed = []; warnings.simplefilter("ignore")                     # what Python says about their code is not our business
        for f in self.files():
            try:
                with open(os.path.join(self.root, f), "rb") as h: raw = h.read()
                tree = ast.parse(raw); src = raw.decode("utf-8-sig", "replace")
            except (SyntaxError, ValueError, RecursionError) as e: failed.append("%s (%s)" % (f, e.__class__.__name__)); continue
            name = re.sub(r"^(src|lib)\.", "", f[:-3].replace("/", ".")); package = name.endswith(".__init__") or name == "__init__"
            if package: name = name[:-9].rstrip(".") or "__init__"
            # not splitlines(): it also splits at form feeds, and then the line numbers are wrong
            self.modules[name] = Module(name, f, tree, src.replace("\r\n", "\n").replace("\r", "\n").split("\n"), package)
        for m in self.modules.values():
            for n in ast.walk(m.tree):
                if isinstance(n, ast.Expr) and isinstance(n.value, ast.Constant) and isinstance(n.value.value, str): self.docs.update((m.file, i) for i in range(n.lineno, n.end_lineno + 1))
        if failed: self.warnings.append("%d file(s) could not be read, so they are missing here: %s" % (len(failed), ", ".join(failed[:5])))
        for name in self.modules:
            parts = name.split("."); self.prefixes.update(".".join(parts[:i]) for i in range(1, len(parts)))
        for m in self.modules.values(): self.declare(m)
        for c in self.classes.values(): self.types_of(c)
        for c in self.classes.values():
            for b in self.bases(c): b.subs.append(c)
        for m in self.modules.values():
            for s in m.tree.body:
                if isinstance(s, ast.Assign) and len(s.targets) == 1 and isinstance(s.targets[0], ast.Name): m.types[s.targets[0].id] = self.typ(s.value, m, None, {})
                elif isinstance(s, ast.AnnAssign) and isinstance(s.target, ast.Name): m.types[s.target.id] = self.annotation(s.annotation, m)
        for id, (m, node, k, inner) in self.nodes.items(): Body(self, m, self.units[id], node, k, inner).run()
        self.find_entries()
        for key, label in self.rules["not_covered"].items():
            if key in self.seen_ext: self.warnings.append("%s is used. This version covers plain Python only, so what %s starts is not listed as a flow." % (label, label))
        return self

    # ---- units ----
    def unit(self, id, m, first, last, without=(), part=True):
        gone = set(); [gone.update(range(a, b + 1)) for a, b in without]
        lines = [(n, m.lines[n - 1]) for n in range(first, min(last, len(m.lines)) + 1) if n not in gone]
        base, i = id, 2
        while id in self.units: id = "%s~%d" % (base, i); i += 1        # defined twice, such as in if/else
        self.units[id] = Unit(id, m.file, first, last, text_hash([l for _, l in lines]), lines, part)
        return id

    def declare(self, m):
        taken = []
        def span(n): return min([n.lineno] + [d.lineno for d in getattr(n, "decorator_list", [])]), n.end_lineno
        def func(n, prefix, k):
            a, b = span(n); id = self.unit(prefix + "." + n.name, m, a, b); inner = {}
            self.nodes[id] = (m, n, k, inner)
            for x in inside(n):
                if isinstance(x, FUNC): inner[x.name] = func(x, id, k)
            return id
        def klass(n, prefix):
            a, b = span(n); parts = [span(x) for x in n.body if isinstance(x, FUNC + (ast.ClassDef,))]
            id = self.unit(prefix + "." + n.name, m, a, b, parts); k = self.classes[id] = Klass(id, m, n); self.nodes[id] = (m, n, k, {})
            for x in n.body:
                if isinstance(x, FUNC):
                    k.methods[x.name] = func(x, id, k); self.by_method.setdefault(x.name, []).append(k.methods[x.name])
                elif isinstance(x, ast.ClassDef): k.attrs[x.name] = ("class", klass(x, id))
            return id
        def body(stmts):
            for n in stmts:
                if isinstance(n, FUNC): m.names[n.name] = ("unit", func(n, m.name, None)); taken.append(span(n))
                elif isinstance(n, ast.ClassDef): m.names[n.name] = ("class", klass(n, m.name)); taken.append(span(n))
                elif isinstance(n, (ast.Assign, ast.AnnAssign)):
                    for t in (n.targets if isinstance(n, ast.Assign) else [n.target]):
                        if isinstance(t, ast.Name) and t.id not in m.names and n.value is not None:
                            id = self.unit(m.name + "." + t.id, m, *span(n), part=False); m.names[t.id] = ("unit", id); self.known[id] = (m, t.id); self.nodes[id] = (m, n, None, {}); taken.append(span(n)); break
                elif isinstance(n, ast.Import):
                    for x in n.names: m.names[x.asname or x.name.split(".")[0]] = ("module", x.name if x.asname else x.name.split(".")[0]); self.note(x.name, m)
                elif isinstance(n, ast.ImportFrom): self.imported(n, m, m.names)
                elif isinstance(n, ast.If):
                    if not is_main(n): body(n.body); body(n.orelse)
                elif isinstance(n, ast.Try):
                    body(n.body); [body(h.body) for h in n.handlers]; body(n.orelse)
        body(m.tree.body)
        id = self.unit(m.name, m, 1, max(1, len(m.lines)), taken, part=False); self.nodes[id] = (m, m.tree, None, {}); m.unit = id

    def note(self, name, m):
        if not self.find(name, m): self.seen_ext.add(name.split(".")[0])

    def imported(self, n, m, names):
        base = n.module or ""
        if n.level:
            parts = m.name.split("."); parts = parts[:len(parts) - n.level + (1 if m.package else 0)]
            base = ".".join(parts + ([n.module] if n.module else []))
        else: self.note(base, m)
        for x in n.names:
            if x.name == "*": m.stars.append(base)
            else: names[x.asname or x.name] = ("from", base, x.name)

    def find(self, name, m):
        """A module of this repository: by its full name, or next to the file that imports it, as in a folder of scripts."""
        if name in self.modules: return self.modules[name]
        parts = m.name.split(".")
        for i in range(len(parts) - (0 if m.package else 1), 0, -1):
            hit = self.modules.get(".".join(parts[:i] + [name]))
            if hit: return hit
        return self.modules.get("__init__") if name == "" else None

    # ---- names and types. A target is (what, id): unit, class, module, or ext = a name outside this repository ----
    def look(self, m, name, depth=0):
        if depth > 12: return None
        t = m.names.get(name)
        if t is None:
            for s in m.stars:
                o = self.find(s, m)
                hit = self.look(o, name, depth + 1) if o else None
                if hit: return hit
            return None
        if t[0] == "module": return ("module", self.find(t[1], m).name) if self.find(t[1], m) else ("module", t[1]) if t[1] in self.prefixes else ("ext", t[1])
        if t[0] == "from":
            o = self.find(t[1], m)
            if o and o is not m:
                hit = self.look(o, t[2], depth + 1)
                if hit: return hit
            sub = self.find((t[1] + "." + t[2]).strip("."), m)
            if sub: return ("module", sub.name)
            return None if o else ("ext", t[1] + "." + t[2])
        return t

    def member(self, t, name):
        if t is None: return None
        if t[0] == "ext": return ("ext", t[1] + "." + name)
        if t[0] == "module":
            m = self.modules.get(t[1])
            hit = self.look(m, name) if m else None
            if hit: return hit
            return ("module", t[1] + "." + name) if t[1] + "." + name in self.modules or t[1] + "." + name in self.prefixes else None
        if t[0] in ("class", "object"):
            k = self.classes[t[1]]; outside = None
            for c in self.mro(k):
                if name in c.methods: return ("unit", c.methods[name])
                if c.attrs.get(name): return c.attrs[name]
                outside = outside or next((b for b in self.outside(c)), None)
            return ("ext", outside + "." + name) if outside else None
        return None

    def resolve(self, e, m, k, local):
        if isinstance(e, ast.Name):
            if e.id in local: return local[e.id]
            t = self.look(m, e.id)
            if t: return t
            if e.id == "cls" and k: return ("class", k.id)
            return ("ext", e.id) if hasattr(builtins, e.id) else None
        if isinstance(e, ast.Attribute):
            b = e.value
            if isinstance(b, ast.Call) and isinstance(b.func, ast.Name) and b.func.id == "super" and k:
                for c in self.mro(k)[1:]:
                    if e.attr in c.methods: return ("unit", c.methods[e.attr])
                return None
            return self.member(self.typ(b, m, k, local), e.attr)
        return None

    def typ(self, e, m, k, local):
        """What an expression is. object = an instance of a class in this repository."""
        if isinstance(e, ast.Await): return self.typ(e.value, m, k, local)
        if isinstance(e, ast.Name) and e.id in ("self", "cls") and k and e.id not in local: return ("object", k.id)
        if isinstance(e, ast.Name) and e.id not in local:
            t = self.look(m, e.id)
            if t and t[0] == "unit":
                o, n = self.known.get(t[1], (None, None))
                if o and o.types.get(n): return o.types[n]
        if isinstance(e, ast.Call):
            t = self.resolve(e.func, m, k, local)
            if t is None: return None
            if t[0] == "class": return ("object", t[1])
            if t[0] == "ext": return t
            if t[0] == "unit":
                om, node, ok, _ = self.nodes[t[1]]
                return self.annotation(node.returns, om) if isinstance(node, FUNC) and node.returns else None
        if isinstance(e, ast.Constant): return ("ext", type(e.value).__name__) if e.value is not None else None
        if isinstance(e, ast.JoinedStr): return ("ext", "str")
        if isinstance(e, (ast.List, ast.ListComp)): return ("ext", "list")
        if isinstance(e, (ast.Dict, ast.DictComp)): return ("ext", "dict")
        if isinstance(e, (ast.Set, ast.SetComp)): return ("ext", "set")
        if isinstance(e, ast.BinOp) and isinstance(e.op, ast.Div): return self.typ(e.left, m, k, local)       # a path
        if isinstance(e, ast.BoolOp): return next((t for t in (self.typ(v, m, k, local) for v in e.values) if t), None)
        if isinstance(e, ast.IfExp): return self.typ(e.body, m, k, local) or self.typ(e.orelse, m, k, local)
        t = self.resolve(e, m, k, local)
        return t if t and t[0] != "unit" else None

    def annotation(self, a, m):
        if isinstance(a, ast.Constant) and isinstance(a.value, str):
            try: a = ast.parse(a.value, mode="eval").body
            except SyntaxError: return None
        if isinstance(a, ast.BinOp): return self.annotation(a.left, m) or self.annotation(a.right, m)
        if isinstance(a, ast.Subscript):
            n = a.value.attr if isinstance(a.value, ast.Attribute) else getattr(a.value, "id", "")
            if n in ("Optional", "Type", "type", "Annotated", "Final", "ClassVar", "Awaitable"):
                s = a.slice; s = getattr(s, "value", s) if s.__class__.__name__ == "Index" else s
                return self.annotation(s.elts[0] if isinstance(s, ast.Tuple) and s.elts else s, m)
            a = a.value
        if not isinstance(a, (ast.Name, ast.Attribute)): return None
        t = self.resolve(a, m, None, {})
        return ("object", t[1]) if t and t[0] == "class" else t if t and t[0] == "ext" and t[1] not in ("typing.Any", "typing.Callable", "object") else None

    def bases(self, c):
        found = (self.resolve(b, c.module, None, {}) for b in c.node.bases)
        return [self.classes[t[1]] for t in found if t and t[0] == "class" and t[1] != c.id]

    def outside(self, c):
        for b in c.node.bases:
            t = self.resolve(b.value if isinstance(b, ast.Subscript) else b, c.module, None, {})
            if t and t[0] == "ext" and t[1] not in PLAIN_BASES and not t[1].endswith(("Error", "Exception", "Warning")): yield t[1]

    def mro(self, k):
        if k.line: return k.line
        out, todo = [], [k]
        while todo:
            c = todo.pop(0)
            if c not in out: out.append(c); todo += self.bases(c)
        k.line = out
        return out

    def types_of(self, c):
        """What self.x is, from the class body and from assignments in its methods."""
        for s in c.node.body:
            if isinstance(s, ast.AnnAssign) and isinstance(s.target, ast.Name): c.attrs.setdefault(s.target.id, self.annotation(s.annotation, c.module))
            elif isinstance(s, ast.Assign):
                for t in s.targets:
                    if isinstance(t, ast.Name): c.attrs.setdefault(t.id, self.typ(s.value, c.module, None, {}))
        for f in c.node.body:
            if not isinstance(f, FUNC): continue
            local = self.params(f, c.module, c)
            for s in ast.walk(f):
                if isinstance(s, (ast.Assign, ast.AnnAssign)):
                    for t in (s.targets if isinstance(s, ast.Assign) else [s.target]):
                        if isinstance(t, ast.Attribute) and isinstance(t.value, ast.Name) and t.value.id == "self" and not c.attrs.get(t.attr) and t.attr not in c.methods:
                            c.attrs[t.attr] = (self.annotation(s.annotation, c.module) if isinstance(s, ast.AnnAssign) else None) or (self.typ(s.value, c.module, c, local) if s.value else None)

    def params(self, f, m, k):
        a = f.args; out = {}
        for x in getattr(a, "posonlyargs", []) + a.args + a.kwonlyargs + [y for y in (a.vararg, a.kwarg) if y]:
            if x.arg in ("self", "cls") and k: continue
            out[x.arg] = self.annotation(x.annotation, m) if x.annotation else None
        return out

    # ---- where a flow starts ----
    def find_entries(self):
        used, seen = set(), set()
        for u in self.units.values():
            for e in u.edges: used.add(e[0])
        def add(kind, trigger, id):
            if id and (kind, trigger) not in seen: seen.add((kind, trigger)); self.entries.append(Entry(kind, trigger, id))
        for name, target in self.scripts():
            mod, _, fn = target.partition(":"); m = self.modules.get(mod.strip()); t = ("module", m.name) if m else None
            for part in fn.split("[")[0].strip().split("."): t = self.member(t, part) if part else t
            if t and t[0] in ("unit", "class"): add("COMMAND", name, t[1])
            else: self.warnings.append("The command %s starts %s, which was not found." % (name, target))
        imported = set()
        for m in self.modules.values():
            for n in ast.walk(m.tree):
                if isinstance(n, ast.ImportFrom):
                    names = {}; self.imported(n, m, names)
                    for t in list(names.values()): imported.update(x.name for x in (self.find(t[1], m), self.find((t[1] + "." + t[2]).strip("."), m)) if x)
                elif isinstance(n, ast.Import): imported.update(x.name for x in (self.find(y.name, m) for y in n.names) if x)
        for m in self.modules.values():
            main = [n for n in m.tree.body if isinstance(n, ast.If) and is_main(n)]
            if m.name.split(".")[-1] == "__main__" : add("SCRIPT", "python -m " + (m.name.rpartition(".")[0] or m.file), m.unit)
            elif main: add("SCRIPT", "python " + m.file, m.unit)
            elif m.name not in imported and not m.package and any(isinstance(n, (ast.Expr, ast.For, ast.While, ast.With)) and any(isinstance(x, ast.Call) for x in ast.walk(n)) for n in m.tree.body):
                add("SCRIPT", "python " + m.file, m.unit)
        for id, (m, n, k, _) in self.nodes.items():
            if isinstance(n, FUNC):
                for d in n.decorator_list:
                    c = d.func if isinstance(d, ast.Call) else d; dotted = name_of(c)
                    if dotted and "." in dotted and self.command.search(dotted):
                        given = d.args[0].value if isinstance(d, ast.Call) and d.args and isinstance(d.args[0], ast.Constant) and isinstance(d.args[0].value, str) else n.name.replace("_", "-")
                        add("COMMAND", dotted.rsplit(".", 1)[0] + " " + given, id)
            for x in inside(n) if not isinstance(n, ast.Module) else ast.walk(n):
                # argparse: sub.add_parser("copy") ... set_defaults(func=copy)
                if isinstance(x, ast.Call) and isinstance(x.func, ast.Attribute) and x.func.attr == "set_defaults":
                    for w in x.keywords:
                        t = self.resolve(w.value, m, k, {}) if w.arg and isinstance(w.value, (ast.Name, ast.Attribute)) else None
                        if t and t[0] == "unit" and isinstance(self.nodes[t[1]][1], FUNC): add("COMMAND", "subcommand " + t[1].rsplit(".", 1)[-1], t[1])
        # what other projects can import: __all__, and the names a package offers in its __init__
        for m in self.modules.values():
            offered = [e.value for n in m.tree.body if isinstance(n, ast.Assign) and any(isinstance(t, ast.Name) and t.id == "__all__" for t in n.targets) and isinstance(n.value, (ast.List, ast.Tuple)) for e in n.value.elts if isinstance(e, ast.Constant)]
            if not offered and m.package: offered = [x for x, t in m.names.items() if not x.startswith("_") and t[0] == "from"]
            for x in offered:
                t = self.look(m, x) if isinstance(x, str) else None
                if not t: continue
                if t[0] == "unit" and isinstance(self.nodes[t[1]][1], FUNC): add("PUBLIC", m.name + "." + x, t[1])
                elif t[0] == "class":
                    for name, id in self.classes[t[1]].methods.items():
                        if not name.startswith("_"): add("PUBLIC", "%s.%s.%s" % (m.name, x, name), id)

    def scripts(self):
        """Commands that an installation creates. Read by hand, because tomllib is missing before Python 3.11."""
        def lines(f):
            try:
                with open(os.path.join(self.root, f), encoding="utf-8", errors="replace") as h: return h.read()
            except OSError: return ""
        section = ""
        for l in lines("pyproject.toml").splitlines():
            if l.strip().startswith("["): section = l.strip()
            elif section in ("[project.scripts]", "[project.gui-scripts]", "[tool.poetry.scripts]"):
                x = re.match(r"""\s*["']?([\w.-]+)["']?\s*=\s*["']([\w.]+:[\w.]+)""", l)
                if x: yield x.group(1), x.group(2)
        for x in re.finditer(r"""(?m)^\s*["']?([\w.-]+)\s*=\s*([\w.]+:[\w.]+)""", "\n".join(re.findall(r"(?s)console_scripts[\"']?\s*[=:]\s*(.*?)(?:\n\s*\n|\]|\Z)", lines("setup.cfg") + "\n\n" + lines("setup.py")))): yield x.group(1), x.group(2)


def is_main(n): return isinstance(n.test, ast.Compare) and isinstance(n.test.left, ast.Name) and n.test.left.id == "__name__"


def name_of(e):
    if isinstance(e, ast.Name): return e.id
    if isinstance(e, ast.Attribute): b = name_of(e.value); return b + "." + e.attr if b else None


def inside(n):
    """The nodes in a function or class, in the order of the code, without what belongs to a function or class inside it."""
    if not hasattr(n, "_inside"):
        out, todo = [], list(ast.iter_child_nodes(n))[::-1]
        while todo:
            x = todo.pop(); out.append(x)
            if not isinstance(x, FUNC + (ast.ClassDef,)): todo += list(ast.iter_child_nodes(x))[::-1]
        n._inside = out
    return n._inside


class Body:
    """Everything one unit uses, checks and touches."""
    def __init__(self, r, m, unit, node, k, inner):
        self.r, self.m, self.u, self.node, self.k, self.local = r, m, unit, node, k, {}
        self.inner, self.edges = {n: ("unit", i) for n, i in inner.items()}, {}

    def nodes(self):
        n = self.node
        if isinstance(n, ast.Module):
            own = {l for l, _ in self.u.lines}
            for s in n.body:
                if s.lineno in own or isinstance(s, (ast.If, ast.Try)): yield s; yield from (x for x in inside(s) if not hasattr(x, "lineno") or x.lineno in own)
        else: yield from inside(n)

    def run(self):
        n, r = self.node, self.r
        if isinstance(n, FUNC): self.local.update(r.params(n, self.m, self.k))
        outer = self.u.id.rsplit(".", 1)[0]                              # a function in a function sees the variables around it
        if isinstance(n, FUNC) and outer in r.nodes and isinstance(r.nodes[outer][1], FUNC):
            o = Body(r, self.m, r.units[outer], r.nodes[outer][1], self.k, r.nodes[outer][3]); o.collect(); self.local = {**o.local, **self.local}
        self.collect()
        for x in self.nodes():
            if isinstance(x, ast.Call): self.call(x)
            elif isinstance(x, (ast.Name, ast.Attribute)) and isinstance(x.ctx, ast.Load): self.use(x, "uses")
            elif isinstance(x, ast.If): self.condition(x)
            elif isinstance(x, ast.Raise): self.rule(x, "refuses")
            elif isinstance(x, ast.Assert): self.rule(x, "asserts")
            texts = [y.value for y in (x.args + [k.value for k in x.keywords] if isinstance(x, ast.Call) else x.elts if isinstance(x, (ast.Tuple, ast.List)) else [x]) if isinstance(y, ast.Constant) and isinstance(y.value, str)]
            if texts and "." in texts[0]: self.named(texts)
        if self.u.id in r.known: self.edge(self.m.unit, "set up by", True)          # the rest of the file has run before anyone can use it
        self.u.edges = [(to, how, sure) for to, (how, sure) in self.edges.items()]
        self.u.rules = [v for _, v in sorted({q[0]: q for q in self.u.rules}.items())]

    def named(self, texts):
        """("shop.export", "CsvExport") or "shop.export:CsvExport": code that is loaded by its name."""
        r = self.r; first = texts[0].replace(":", ".")
        for id in [first] + [first + "." + t for t in texts[1:] if first in r.modules]:
            if id not in r.units or not r.units[id].part: continue
            self.edge(id, "named in text", False)
            if id in r.classes: [self.edge(m, "named in text", False) for n, m in r.classes[id].methods.items() if n == "__init__" or not n.startswith("_")]

    def collect(self):
        r = self.r; self.local.update(self.inner)
        if not isinstance(self.node, FUNC): return
        names = {}
        for x in inside(self.node):
            if isinstance(x, ast.ImportFrom): r.imported(x, self.m, names)
            elif isinstance(x, ast.Import):
                for y in x.names: names[y.asname or y.name.split(".")[0]] = ("module", y.name if y.asname else y.name.split(".")[0])
        for n, t in names.items():
            keep = self.m.names.get(n); self.m.names[n] = t; self.local[n] = r.look(self.m, n)
            if keep is None: del self.m.names[n]
            else: self.m.names[n] = keep
        for x in inside(self.node):
            if isinstance(x, ast.Assign):
                for t in x.targets:
                    if isinstance(t, ast.Name): self.local[t.id] = r.typ(x.value, self.m, self.k, self.local) or self.local.get(t.id)
            elif isinstance(x, ast.AnnAssign) and isinstance(x.target, ast.Name): self.local[x.target.id] = r.annotation(x.annotation, self.m)
            elif isinstance(x, (ast.With, ast.AsyncWith)):
                for i in x.items:
                    if isinstance(i.optional_vars, ast.Name): self.local[i.optional_vars.id] = r.typ(i.context_expr, self.m, self.k, self.local)
            elif isinstance(x, (ast.For, ast.AsyncFor, ast.comprehension)):
                for t in ast.walk(x.target):
                    if isinstance(t, ast.Name): self.local.setdefault(t.id, None)

    def edge(self, id, how, sure):
        if id == self.u.id: return
        old = self.edges.get(id)
        if old is None or (sure and not old[1]): self.edges[id] = (how, sure)

    def use(self, e, how):
        t = self.r.resolve(e, self.m, self.k, self.local)
        if t: self.go(t, how, isinstance(e, ast.Attribute))
        return t

    def go(self, t, how, attribute):
        r = self.r
        if t[0] == "unit":
            self.edge(t[1], how, True); o = r.nodes[t[1]]
            if o[2] and attribute and isinstance(o[1], FUNC):            # the object may be of a class that does it in its own way
                name = o[1].name; found = r.overrides.get(t[1])
                if found is None:
                    found, todo, seen = [], list(o[2].subs), set()
                    while todo:
                        c = todo.pop()
                        if c.id in seen: continue
                        seen.add(c.id); todo += c.subs
                        if name in c.methods: found.append(c.methods[name])
                    r.overrides[t[1]] = found
                if len(found) > 5: self.gap(None, "%s is done in %d ways in subclasses; which one runs is decided at run time" % (name, len(found)))
                else: [self.edge(x, how, False) for x in found]
        elif t[0] == "class":
            self.edge(t[1], how, True); k = r.classes[t[1]]
            if k.calls is None: k.calls = list(self.made(k))
            for x in k.calls: self.edge(*x)

    def made(self, k):
        r = self.r
        for c in r.mro(k):
            for name, id in c.methods.items():
                if name in ("__init__", "__post_init__", "__new__"): yield id, "calls", True
                elif name in ("__enter__", "__exit__", "__call__", "__iter__", "__next__", "__aenter__", "__aexit__", "__getattr__"): yield id, "calls", False
            base = next((b for x in r.mro(c) for b in r.outside(x)), None)
            if base:                                                  # a library calls these, such as run() of a Thread
                for name, id in c.methods.items():
                    if not name.startswith("__"): yield id, "called by " + base, False

    def quote(self, n):
        return next((l.strip() for l in self.m.lines[n.lineno - 1:n.end_lineno] if l.strip()), "")

    def gap(self, n, text):
        g = (n.lineno if n is not None else self.u.line, text)
        if g not in self.u.gaps: self.u.gaps.append(g)

    def call(self, x):
        r, f = self.r, x.func; r.calls += 1
        t = r.resolve(f, self.m, self.k, self.local)
        if t:
            r.resolved += 1; self.go(t, "calls", isinstance(f, ast.Attribute))
            if t[0] == "ext": self.outside(x, t[1])
            return
        if isinstance(f, ast.Attribute):
            if re.search(r"\.(execute|executemany|executescript|write_text|write_bytes|read_text|read_bytes)$", "." + f.attr): self.outside(x, "?." + f.attr); r.resolved += 1; return
            could = r.by_method.get(f.attr, [])
            if f.attr in COMMON or f.attr.startswith("__") or not could: return
            if len(could) <= 3: r.resolved += 1; [self.edge(i, "calls", False) for i in could]
            else: self.gap(x, "%s() could be one of %d methods" % (ast_text(f, self.m), len(could)))
        elif isinstance(f, ast.Call) and isinstance(f.func, ast.Name) and f.func.id == "getattr" or isinstance(f, ast.Subscript) or isinstance(f, ast.Name):
            self.gap(x, "%s() is chosen at run time" % ast_text(f, self.m))

    def outside(self, x, name):
        if name in ("getattr",) and len(x.args) > 1 and not isinstance(x.args[1], ast.Constant): self.gap(x, "getattr with a name that is worked out at run time")
        if name in ("open", "io.open") or name.startswith("pathlib") and name.endswith(".open"):
            i = 0 if name.startswith("pathlib") else 1
            mode = x.args[i] if len(x.args) > i else next((w.value for w in x.keywords if w.arg == "mode"), None)
            mode = mode.value if isinstance(mode, ast.Constant) else "r" if mode is None else "?"
            self.exit(x, "FILE", "write" if re.search("[wax+]", str(mode)) else "read" if mode != "?" else "open"); return
        if name in ("sys.exit", "exit", "quit", "os._exit") or name.endswith(".ArgumentParser.error"): self.rule(x, "stops"); return
        if name.endswith(".add_argument") and any(w.arg in ("required", "choices") for w in x.keywords): self.rule(x, "asks for")
        for pattern, kind, op in self.r.exits:
            if pattern.search(name): self.exit(x, kind, op); return

    def exit(self, x, kind, op):
        a = x.args[0] if x.args else None; target = ""
        if isinstance(a, (ast.Constant, ast.JoinedStr)): target = " ".join(str(a.value).split()) if isinstance(a, ast.Constant) else ast_text(a, self.m)
        elif a is not None: target = ast_text(a, self.m)
        if kind == "DATABASE" and op == "sql":
            s = re.match(r"(?is)\W*(select|insert|update|delete|create|drop|alter|replace|merge|with)\b", target)
            if s: op = "read" if s.group(1).lower() == "select" else "write"
        self.u.exits.append((x.lineno, kind, op, target[:120], self.quote(x)))

    def rule(self, x, what):
        self.u.rules.append((x.lineno, what, " ".join(ast_text(x, self.m).split())[:200], self.quote(x)))

    def condition(self, x):
        def stops(b): return any(isinstance(s, (ast.Raise, ast.Return, ast.Continue, ast.Break)) or isinstance(s, ast.Expr) and isinstance(s.value, ast.Call) and (name_of(s.value.func) or "").endswith(("exit", ".error")) for s in b)
        if stops(x.body) or stops(x.orelse): self.rule(x, "decides"); self.u.rules[-1] = (x.lineno, "decides", "if " + " ".join(ast_text(x.test, self.m).split())[:200], self.quote(x))


def ast_text(n, m):
    if n.lineno == n.end_lineno: return m.lines[n.lineno - 1].encode()[n.col_offset:n.end_col_offset].decode("utf-8", "replace")
    return "\n".join([m.lines[n.lineno - 1].encode()[n.col_offset:].decode("utf-8", "replace")] + m.lines[n.lineno:n.end_lineno - 1] + [m.lines[n.end_lineno - 1].encode()[:n.end_col_offset].decode("utf-8", "replace")])
