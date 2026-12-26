"""What does not depend on the language: flows, capabilities, what changed, story files and the report."""
import hashlib, json, os, re, tempfile
from collections import namedtuple

VERSION = "1"
IGNORED = {"capmap-out", "capabilities", "checks", "node_modules", "__pycache__", "venv", "env"}
MAX_STEPS = 150
Entry = namedtuple("Entry", "kind trigger unit")
VERDICTS = {"exists": "Exists", "extend": "Extend", "no evidence found": "No evidence found", "can't tell": "Can't tell", "new": "New"}
EXAMPLE = '{"title": "...", "criteria": [{"id": "AC1", "text": "..."}]}'


class Problem(Exception): pass


def sha(s): return hashlib.sha256(s.encode("utf-8", "surrogatepass")).hexdigest()
def tight(s): return re.sub(r"\s+", "", s)
def one_line(s): return re.sub(r"\s+", " ", str(s)).strip()
def cell(s): return one_line(s).replace("|", "\\|")
def slug(s): return re.sub(r"^-|-$", "", re.sub(r"[\W_]+", "-", s.lower())) or "story"
def dump(o): return json.dumps(o, indent=2, ensure_ascii=False) + "\n"
def count(n, one, many=None): return "%d %s" % (n, one if n == 1 else many or one + "s")


def write(path, text):
    """Whole or not at all, so that a stopped run leaves no half file."""
    d = os.path.dirname(os.path.abspath(path)); os.makedirs(d, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=d)
    with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as h: h.write(text)
    os.chmod(tmp, 0o644); os.replace(tmp, path)


def load(path):
    try:
        with open(path, encoding="utf-8-sig") as h: return json.load(h)
    except FileNotFoundError: raise Problem("No such file: %s" % path)
    except UnicodeDecodeError: raise Problem("%s is not UTF-8 text" % path)
    except ValueError as e: raise Problem("%s is not valid JSON: %s" % (path, e))


class Unit:
    def __init__(self, id, file, line, end, hash, lines, part=True):
        self.part = part                                                 # a function or class, and not a constant or the rest of a file
        self.id, self.file, self.line, self.end, self.hash, self.lines = id, file, line, end, hash, lines
        self.edges, self.rules, self.exits, self.gaps = [], [], [], []


class Secrets:
    """Masks passwords and keys before code is written anywhere."""
    NAME = r"[\w.-]*(?:password|passwd|passphrase|secret|token|api_?key|access_?key|private_?key|credential)s?[\w-]*"
    ASSIGNED = re.compile(r"(?i)(" + NAME + r"[\"']?\]?\s*(?::\s*\w+\s*)?(?:=|:|,|==|!=|===|!==|\|\||\bor\b)\s*[frbu]{0,2})([\"'`])((?:(?!\2)[^\\\n]|\\.)+)\2")
    KNOWN = re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|\Z)|\b(?:AKIA|ASIA)[A-Z0-9]{16}\b|\bgh[pousr]_\w{30,}|\bgithub_pat_\w{30,}|\bsk[-_][\w-]{20,}|\bxox[abprs]-[\w-]{10,}|\bAIza[\w-]{30,}|\beyJ[\w-]{10,}\.[\w-]{10,}\.[\w-]*|(?<=://)[^\s:/@\"'{}$]+:[^\s/@\"'{}$]+(?=@)")

    def __init__(self, texts):
        self.values, self.done = set(), {}
        for t in texts:
            for m in self.ASSIGNED.finditer(t):
                v = m.group(3)
                # also mask it where another line uses it, if it is not just a word
                if self.real(v) and len(v) >= 8 and re.search(r"\d|[^\w\s]", v): self.values.add(v)
        self.anywhere = re.compile("|".join(re.escape(v) for v in sorted(self.values, key=len, reverse=True))) if self.values else None

    @staticmethod
    def real(v): return len(v) > 3 and " " not in v and not re.match(r"^[\w.\[\]-]*(password|passwd|secret|token|key|credential)[\w.\[\]-]*$|^[.#/?*]|^\$?\{|^%[(s]|^<|^https?://[^@]*$", v, re.I)

    def mask(self, s):
        m = self.done.get(s)
        if m is None: m = self.done[s] = self.masked(s)
        return m

    def masked(self, s):
        s = self.KNOWN.sub("[MASKED]", s)
        s = self.ASSIGNED.sub(lambda m: m.group(1) + m.group(2) + "[MASKED]" + m.group(2) if self.real(m.group(3)) else m.group(0), s)
        return self.anywhere.sub("[MASKED]", s) if self.anywhere else s


class Index:
    """The code as it is now. Reading it is quick, so every command reads it again and nothing can be out of date."""
    def __init__(self, reader, root):
        self.root, self.units, self.warnings, self.docs = root, reader.units, reader.warnings, reader.docs
        self.calls, self.resolved = reader.calls, reader.resolved
        self.secrets = Secrets("\n".join(l for _, l in u.lines) for u in self.units.values())
        self.inner = {}
        for u in self.units.values():
            for n, _ in u.lines:
                old = self.inner.get((u.file, n))
                if old is None or len(u.lines) < len(old.lines): self.inner[(u.file, n)] = u
        self.flows = sorted((self.flow(e) for e in reader.entries), key=lambda f: (f["kind"], f["trigger"], f["id"]))
        self.reached = {s for f in self.flows for s in f["units"] + f["left"]}

    def flow(self, e):
        steps, sure, todo, starts = {}, {}, [(e.unit, "entry", True)], []
        while todo:
            id, via, certain = todo.pop(0)
            if id in steps:
                if certain and not sure[id]: sure[id] = True; todo += [(t, h, s) for t, h, s in self.units[id].edges if s and h != "starts"]
                continue
            steps[id], sure[id] = via, certain
            for to, how, s in self.units[id].edges:
                if how == "starts": starts.append(to)                    # a flow of its own, such as what a click does
                else: todo.append((to, how, certain and s))
        units = list(steps); left = []
        if len(units) > MAX_STEPS:
            units.sort(key=lambda u: not sure[u]); left = units[MAX_STEPS:]; units = units[:MAX_STEPS]
        return {"id": sha("%s|%s|%s" % (e.kind, e.trigger, e.unit))[:10], "kind": e.kind, "trigger": e.trigger, "entry": e.unit, "units": units, "via": steps, "sure": sure, "left": left, "starts": sorted(set(starts))}

    def evidence(self, u, line, quote):
        q = self.secrets.mask(quote); e = {"code": u.id, "file": u.file, "line": line, "hash": u.hash}
        return e if "[MASKED]" in q or len(tight(q)) < 8 else {**e, "quote": q}

    def flow_json(self, f):
        mask, us = self.secrets.mask, [self.units[i] for i in f["units"]]; sure = f["sure"]
        o = {"id": f["id"], "kind": f["kind"], "trigger": self.secrets.mask(f["trigger"]), "entry": f["entry"]}
        def item(u, line, quote, **more): return {**more, **({} if sure[u.id] else {"confidence": "POSSIBLE"}), "evidence": self.evidence(u, line, quote)}
        o["rules"] = [item(u, l, q, what=w, text=mask(t)) for u in us for l, w, t, q in u.rules]
        o["exits"] = [item(u, l, q, kind=k, op=op, target=mask(t)) for u in us for l, k, op, t, q in u.exits]
        gaps = [{"code": u.id, "line": l, "text": mask(t)} for u in us for l, t in u.gaps]
        if gaps: o["gaps"] = gaps
        if f["starts"]: o["triggers_flows"] = [{"id": x["id"], "trigger": mask(x["trigger"])} for x in self.flows if x["entry"] in f["starts"]]
        if f["left"]: o["left_out"] = f["left"]
        o["steps"] = [{"code": u.id, "via": f["via"][u.id], **({} if sure[u.id] else {"confidence": "POSSIBLE"}), "file": u.file, "line": u.line, "hash": u.hash, "source": mask("\n".join(l for _, l in u.lines))} for u in us]
        return o

    def exits_of(self, f):
        return sorted({"%s %s" % (k, op) for u in f["units"] for _, k, op, _, _ in self.units[u].exits})

    def unreached(self):
        return [u for u in self.units.values() if u.part and u.id not in self.reached and not re.search(r"\.__\w+__$", u.id)]

    # ---- evidence ----
    def path(self, f):
        p = os.path.realpath(os.path.join(self.root, f)); r = os.path.realpath(self.root)
        return p if p.startswith(r + os.sep) and os.path.isfile(p) else None

    def find(self, file, quote, line=None):
        """The line where the quote starts, the nearest one to line. Spacing does not count."""
        with open(self.path(file), encoding="utf-8", errors="replace") as h: lines = h.read().split("\n")
        starts, text = [], ""
        for n, l in enumerate(lines, 1): t = tight(l); starts += [n] * len(t); text += t
        q, hits, i = tight(quote), [], 0
        while q and (i := text.find(q, i)) >= 0: hits.append((starts[i], starts[i + len(q) - 1])); i += 1
        return min(hits, key=lambda h: abs(h[0] - (line or 1))) if hits else None

    def check(self, e, kept=None):
        """(reason why it does not hold or None, changed, the evidence completed)."""
        e = dict(e) if isinstance(e, dict) else {}; quote, code, file = e.get("quote"), e.get("code"), e.get("file")
        old = e.get("hash") or kept
        if not isinstance(quote, str) or len(tight(quote)) < 8: return "has no quote of at least 8 letters or signs", False, e
        if "[MASKED]" in quote or self.secrets.mask(quote) != quote: e["quote"] = self.secrets.mask(quote); return "contains a secret. Quote another line", False, e
        u = self.units.get(code) if isinstance(code, str) else None
        if not isinstance(file, str): file = u.file if u else None
        if file is None: return "names %s, which is not in the code" % (code or "no file"), bool(old), e
        file = re.sub(r"^\./", "", file.replace("\\", "/")); e["file"] = file
        if not self.path(file): return "%s is not a file in this repository" % file, bool(old), e
        if self.no_proof(file): return "%s is documentation, a test, build output or a check file, not proof" % file, False, e
        def file_hash():
            with open(self.path(file), "rb") as h: return hashlib.sha256(h.read().replace(b"\r\n", b"\n")).hexdigest()[:16]
        hit = self.find(file, quote, e.get("line") if isinstance(e.get("line"), int) else (u.line if u else None))
        if not hit: return "the quote is not in %s" % file, bool(old) and old != (u.hash if u else file_hash()), e
        code_file = re.search(r"\.(py|pyi|toml|ya?ml|ini|cfg|sh)$", file) and "#" or re.search(r"\.([cm]?[jt]sx?|java|s?css|less)$", file) and r"//|/?\*|\{/\*"
        if all((file, hit[0] + i) in self.docs for i in range(quote.strip().count("\n") + 1)) or code_file and all(re.match(r"\s*(%s)" % code_file, l) for l in quote.split("\n") if l.strip()): return "quotes a comment. Comments say what code should do", False, e
        e["line"] = hit[0]; here = self.inner.get((file, hit[0]))
        if here:
            if u and u is not here and old == u.hash and u.file == file and u.line <= hit[0] <= u.end: return None, False, e     # it names a larger part around it, which did not change
            e["code"], now = here.id, here.hash
        else: now = file_hash()
        e["hash"] = old or now
        if old and old != now: return "the code changed after it was judged", True, e
        return None, False, e

    @staticmethod
    def no_proof(f):
        parts = f.lower().split("/")
        return bool(re.search(r"\.(md|rst|adoc|snap|lock|map)$|(^|/)(test_[^/]*|[^/]*_test|conftest)\.py$|\.(test|spec|stories)\.[cm]?[jt]sx?$|(^|/)(package-lock\.json|(license|licence|changelog)(\.txt)?)$", f.lower())) or bool(set(parts[:-1]) & {"test", "tests", "__tests__", "__mocks__", "docs", "node_modules", "capmap-out", "capabilities", "checks", "build", "dist", ".git", ".claude"})

    def search(self, words):
        ws = [w.lower() for x in words for w in split(x)]; hits = []
        for u in self.units.values():
            name, text = " ".join(split(u.id)).lower(), None
            score = 3 * sum(w in name for w in ws)
            text = self.secrets.mask("\n".join(l for _, l in u.lines)); low = " ".join(split(text)).lower(); score += sum(w in low for w in ws)
            if all(w in name or w in low for w in ws): hits.append((-score, len(text), u))
        return [u for _, _, u in sorted(hits, key=lambda h: (h[0], h[1], h[2].id))]


def split(s): return [w for w in re.split(r"[\W_]+|(?<=[a-z0-9])(?=[A-Z])", s) if w]


# ---- index ----
def index(ix, out):
    folder = os.path.join(out, "flows"); os.makedirs(folder, exist_ok=True)
    for f in os.listdir(folder):
        if re.search(r"-[0-9a-f]{10}\.json$", f): os.remove(os.path.join(folder, f))
    for f in ix.flows: write(os.path.join(folder, "%s-%s.json" % (slug(f["kind"] + " " + f["trigger"])[:60].strip("-"), f["id"])), dump(ix.flow_json(f)))
    files = {u.file for u in ix.units.values()}; un = ix.unreached(); gaps = sum(len(u.gaps) for u in ix.units.values())
    kinds = {}
    for f in ix.flows: kinds[f["kind"]] = kinds.get(f["kind"], 0) + 1
    head = ["Files: %d" % len(files), "Flows: %d%s" % (len(ix.flows), " (%s)" % ", ".join("%s %d" % k for k in sorted(kinds.items())) if kinds else ""),
            "Calls: %d, of which %d%% are resolved" % (ix.calls, 100 * ix.resolved // max(1, ix.calls)), "Gaps, where the code decides at run time what to call: %d" % gaps, "Code that no flow reaches: %s" % count(len(un), "part")]
    warn = ["WARNING: " + w for w in ix.warnings] + ([] if ix.flows else ["WARNING: no flows were found. Stories can still be checked, but look at how this project is started."])
    b = ["# What this code does", ""] + ["- " + h for h in head] + [""] + ["**%s**\n" % w for w in warn] + ["## Flows", "", "| Id | Kind | Trigger | Starts at | What it touches |", "|---|---|---|---|---|"]
    b += ["| %s | %s | %s | %s:%d | %s |" % (f["id"], f["kind"], cell(ix.secrets.mask(f["trigger"])), ix.units[f["entry"]].file, ix.units[f["entry"]].line, ", ".join(ix.exits_of(f)) or "-") for f in ix.flows]
    b += ["", "## Code that no flow reaches", "", "Unused, or started in a way that capmap does not see.", ""] + ["- `%s` %s:%d" % (u.id, u.file, u.line) for u in un]
    write(os.path.join(out, "report.md"), "\n".join(b) + "\n")
    return "\n".join(head + warn + ["", "Wrote " + out])


def flows(ix):
    return "\n".join("%s  %-9s %-50s %s" % (f["id"], f["kind"], ix.secrets.mask(f["trigger"]), ", ".join(ix.exits_of(f)) or "-") for f in ix.flows) or "No flows."


def flow(ix, id):
    hit = [f for f in ix.flows if f["id"].startswith(id)]
    if len(id) < 4 or not hit: raise Problem("No flow %s. Use the id from capmap flows, at least its first 4 characters." % id)
    if len(hit) > 1: raise Problem("More than one flow starts with " + id)
    return dump(ix.flow_json(hit[0])).rstrip()


def search(ix, words):
    lines = []
    for u in ix.search(words)[:30]:
        fs = [f for f in ix.flows if u.id in f["units"]]
        lines.append("%s  %s:%d\n    %s" % (u.id, u.file, u.line, "; ".join("%s %s" % (f["id"], ix.secrets.mask(f["trigger"])) for f in fs[:4]) + (" and %d more" % (len(fs) - 4) if len(fs) > 4 else "") if fs else "no flow reaches it"))
    return "\n".join(lines) or "Nothing found."


# ---- capabilities ----
def capability(ix, path):
    """(state, problems, capability with corrected lines)"""
    c, bad, old = load(path), [], []
    if not isinstance(c, dict): return "REJECTED", ["not a JSON object"], c
    keys = {"id", "name", "description", "actor", "flows", "rules", "effects"}
    if keys - set(c): bad.append("missing: " + ", ".join(sorted(keys - set(c))))
    if set(c) - keys: bad.append("unknown: " + ", ".join(sorted(set(c) - keys)))
    if c.get("id") != os.path.basename(path)[:-5]: bad.append("id must be the same as the file name")
    for k in ("name", "description", "actor"):
        if k in c and (not isinstance(c[k], str) or not c[k].strip()): bad.append(k + " is empty")
    known = {f["id"] for f in ix.flows}; fs = c.get("flows") if isinstance(c.get("flows"), list) else []
    if not fs: bad.append("flows is empty")
    gone = [f for f in fs if f not in known]
    items = [(k, n, x) for k in ("rules", "effects") for n, x in enumerate(c.get(k) if isinstance(c.get(k), list) else [], 1)]
    if not items: bad.append("rules and effects are both empty")
    for k, n, x in items:
        at = "%s %d" % (k[:-1], n)
        if not isinstance(x, dict) or not isinstance(x.get("text"), str) or not x["text"].strip() or not isinstance(x.get("evidence"), list) or not x["evidence"]: bad.append(at + " needs a text and evidence"); continue
        for i, e in enumerate(x["evidence"]):
            if not isinstance(e, dict) or not e.get("code") or not e.get("hash"): bad.append("%s: evidence needs code, quote and hash, copied from the flow" % at); continue
            code = e["code"]; why, changed, done = ix.check(e)
            if why is None and done["code"] != code: why, changed = "the quote is in %s, not in %s" % (done["code"], code), code not in ix.units
            if why: (old if changed else bad).append("%s: %s (%s)" % (at, why, code))
            else: x["evidence"][i] = done
    if gone and not bad: old.append("its flow %s is gone" % ", ".join(gone))
    return ("REJECTED", bad, c) if bad else ("STALE", old, c) if old else ("OK", [], c)


def capability_files(path):
    fs = [path] if os.path.isfile(path) else sorted(os.path.join(path, f) for f in os.listdir(path) if f.endswith(".json")) if os.path.isdir(path) else None
    if fs is None: raise Problem("No such file or folder: " + path)
    return fs


def save(ix, path):
    fs = capability_files(path); ok, lines = True, []
    if not fs: raise Problem("No .json files in " + path)
    for f in fs:
        try: state, problems, _ = capability(ix, f)
        except Problem as e: state, problems = "REJECTED", [str(e)]
        ok &= state == "OK"; lines.append("%-9s %s" % (state, f)); lines += ["    " + p for p in problems]
    return ok, "\n".join(lines)


def digests(ix):
    return {f["id"]: (sha("\n".join("%s %s" % (u, ix.units[u].hash) for u in sorted(f["units"])))[:16], f) for f in ix.flows}


def baseline(ix, folder):
    ok, text = save(ix, folder)
    if not ok: raise Problem("No baseline while a capability is not OK:\n" + text)
    used = sorted({u for f in ix.flows for u in f["units"]})
    rows = ["# capmap baseline %s. Written by capmap baseline, do not edit" % VERSION] + ["flow\t%s\t%s\t%s\t%s" % (i, h, f["kind"], one_line(ix.secrets.mask(f["trigger"]))) for i, (h, f) in sorted(digests(ix).items())] + ["code\t%s\t%s" % (u, ix.units[u].hash) for u in used]
    p = os.path.join(folder, "capmap-baseline.tsv"); write(p, "\n".join(rows) + "\n")
    return "Wrote " + p


def delta(ix, folder):
    p = os.path.join(folder, "capmap-baseline.tsv")
    if not os.path.isfile(p): raise Problem("No baseline in %s. Run capmap baseline %s once its capabilities are reviewed." % (folder, folder))
    then, code = {}, {}
    with open(p, encoding="utf-8") as h:
        for l in h.read().splitlines():
            c = l.split("\t")
            if c[0] == "flow" and len(c) == 5: then[c[1]] = c[2:]
            elif c[0] == "code" and len(c) == 3: code[c[1]] = c[2]
    now = digests(ix); lines = []; redo, covered = set(), {}
    changed = {u for u in ix.units if u in code and code[u] != ix.units[u].hash} | {u for u in ix.reached if u not in code}
    users = {u: sum(u in f["units"] for f in ix.flows) for u in changed}; shared = {u for u, n in users.items() if n > 20}
    for f in capability_files(folder):
        try: state, problems, c = capability(ix, f)
        except Problem as e: state, problems, c = "REJECTED", [str(e)], {}
        fs = c.get("flows") if isinstance(c, dict) and isinstance(c.get("flows"), list) else []
        for i in fs: covered.setdefault(i, []).append(os.path.basename(f))
        mine = sorted({u for i in fs if i in now for u in now[i][1]["units"]} & changed)
        if state != "OK": redo.add(f); lines += ["REDO     " + f] + ["    " + x for x in problems] + ["    changed: " + u for u in mine if u not in shared]
        elif [u for u in mine if u not in shared] or any(i in then and i in now and then[i][0] != now[i][0] and not set(now[i][1]["units"]) & changed for i in fs):
            lines += ["CHECK    " + f] + (["    changed: " + u for u in mine if u not in shared] or ["    code that it used is gone"])
    for u in sorted(shared): lines.append("SHARED   %s, used by %d flows" % (u, users[u]))
    for i, (h, f) in sorted(now.items(), key=lambda x: x[1][1]["trigger"]):
        name = "%s  %s %s" % (i, f["kind"], ix.secrets.mask(f["trigger"]))
        if i not in then: lines.append("NEW      " + name)
        elif then[i][0] != h and i not in covered and not (set(f["units"]) & changed <= shared and set(f["units"]) & changed): lines.append("CHANGED  %s, but not described" % name)
    for i, c in sorted(then.items()):
        if i not in now: lines.append("GONE     %s  %s %s" % (i, c[1], c[2]))
    return "\n".join(["WARNING: " + w for w in ix.warnings] + lines) if lines else "Nothing changed since the baseline."


# ---- story ----
def story(path):
    """Brings what a BRD skill wrote into the one structure, or says why not. (json or None, number, changed, problems, remarks)"""
    changed, problems, remarks = [], [], []
    try: m = load(path)
    except Problem as e:
        if not os.path.isfile(path): raise
        return None, 0, [], [str(e).replace(path + " is ", "")], []
    if not isinstance(m, dict) or not isinstance(m.get("criteria"), list): return None, 0, [], ['no list called "criteria" at the top level'], []
    rows = m["criteria"]
    if not rows: problems.append('the list "criteria" is empty')
    title = one_line(m["title"]) if isinstance(m.get("title"), str) and m["title"].strip() else None
    if not title: title = slug(os.path.splitext(os.path.basename(path))[0]); changed.append('title was missing, now "%s"' % title)
    changed += ['left out the field "%s"' % k for k in m if k not in ("title", "criteria")]
    raw = [c.get("id") if isinstance(c, dict) else None for c in rows]; ids = [str(i).strip() if isinstance(i, (str, int, float)) and not isinstance(i, bool) else "" for i in raw]
    used, texts, out = set(), {}, []
    for n, c in enumerate(rows, 1):
        was = ids[n - 1]; id = re.sub(r"^-+|-+$", "", re.sub(r"[^A-Za-z0-9_.-]+", "-", was))
        if not id:
            k = n
            while "AC%d" % k in ids or "AC%d" % k in used: k += 1
            id = "AC%d" % k; changed.append("criterion %d had no usable id, now %s" % (n, id))
        elif id != was: changed.append('id "%s" is now %s' % (was, id))
        if id in used: problems.append("two criteria are called " + id)
        used.add(id); text = c.get("text") if isinstance(c, dict) else c
        if not isinstance(text, str) or not text.strip(): problems.append('%s has no "text"' % id); continue
        if isinstance(c, dict): changed += ['%s: left out the field "%s"' % (id, k) for k in c if k not in ("id", "text")]
        text = one_line(text); same = texts.setdefault(text.lower(), id)
        if same != id: remarks.append("%s says the same as %s" % (id, same))
        if re.search(r"\b(TBD|TODO|TBC)\b|\?\?", text): remarks.append("%s has an open point: %s" % (id, text))
        out.append({"id": id, "text": text})
    return None if problems else dump({"title": title, "criteria": out}), len(out), changed, problems, remarks


def story_command(path):
    js, n, changed, problems, remarks = story(path)
    lines = (["  CHANGED  " + x for x in changed] if js else []) + ["  LOOK AT  " + x for x in remarks] + ["  PROBLEM  " + x for x in problems]
    if not js: return False, "\n".join(lines + ["NOT READY %s: solve the problems and run this again. The file was not changed." % path, "It must look like " + EXAMPLE])
    with open(path, encoding="utf-8", newline="") as h: same = h.read() == js
    if not same: write(path, js)
    return True, "\n".join(lines + ["READY %s: %s" % (path, count(n, "criterion", "criteria"))])


# ---- report ----
class Item:
    def __init__(self, id, text):
        self.id, self.text, self.judged, self.verdict, self.reason, self.missing, self.limits, self.searched, self.flows = id, text, False, None, "", "", [], [], []
        self.proof, self.failed, self.remarks, self.stale, self.reworded, self.review, self.second = [], [], [], False, False, None, None

    def unproven(self): return self.verdict in ("Exists", "Extend") and not self.proof and not self.review
    def shown(self): return self.review["verdict"] if self.review and not self.stale and not self.reworded else "Not judged" if not self.judged else "Can't tell" if self.stale or self.reworded else self.verdict + (", not proven" if self.unproven() else "")
    def tag(self): return ", with limits" if self.limits and self.shown().startswith("Exists") else ", nearby code" if self.nearby() else ""
    def nearby(self): return not self.review and self.shown() == "No evidence found" and bool(self.proof)


def strings(v): return [one_line(x) for x in v if isinstance(x, str) and x.strip()] if isinstance(v, list) else [one_line(v)] if isinstance(v, str) and v.strip() else []


def judge(ix, checks, asked, complete):
    """What a check file says about each criterion, and what of it holds. complete = add keys and hashes to the file."""
    items = {i: Item(i, t) for i, t in asked}; general = []; rows = checks.get("criteria")
    if not isinstance(rows, list): return items, ['no list called "criteria"']
    for r in rows:
        id = r.get("id") if isinstance(r, dict) else None; it = items.get(id) if isinstance(id, str) else None
        if not it: general.append("%s is not a criterion of this story" % id); continue
        if it.judged: general.append("%s is there twice. Only the first one counts" % id); continue
        v = VERDICTS.get(one_line(r.get("verdict") or "").lower().replace("\u2019", "'")); it.judged = v is not None
        it.reason, it.missing, it.limits, it.searched = one_line(r.get("reason") or ""), one_line(r.get("missing") or ""), strings(r.get("limits")), strings(r.get("searched"))
        if not v: it.remarks.append('"%s" is not a verdict' % one_line(r.get("verdict"))); continue
        if v == "New": v = "No evidence found"; it.remarks.append('Only a person can say "New", so this counts as "No evidence found"')
        it.verdict = v; key = sha(it.text)[:8]
        if isinstance(r.get("key"), str) and r["key"] != key: it.reworded = True; it.remarks.append("The wording of the criterion changed after it was judged. Judge it again and leave out the old key")
        elif complete: r["key"] = key
        for n, e in enumerate(r.get("evidence") if isinstance(r.get("evidence"), list) else [], 1):
            why, changed, done = ix.check(e)
            if why and complete and isinstance(e, dict) and "quote" in e: e["quote"] = done["quote"]      # a secret does not stay in the file
            if why: it.failed.append((n, why, done)); it.stale |= changed and v in ("Exists", "Extend"); it.remarks.append("Evidence %d: %s" % (n, why))
            else: it.proof.append(done)
            if complete and isinstance(e, dict) and "quote" in done:
                if not why: e.update(done)
        if it.unproven() and not it.stale: it.remarks.append("Not proven: no quote holds")
        if v == "Extend" and not it.missing: it.remarks.append('"missing" does not say what is missing')
        if v == "No evidence found" and not it.searched: it.remarks.append('"searched" does not say what was searched for')
        known = {f["id"]: f for f in ix.flows}
        for f in strings(r.get("flows")):
            if f in known: it.flows.append(known[f])
            else: it.remarks.append("There is no flow " + f)
        w = r.get("review")
        if isinstance(w, dict):
            rv = VERDICTS.get(one_line(w.get("verdict") or "").lower().replace("\u2019", "'")); by = one_line(w.get("by") or "")
            if rv and by: it.review = {"by": by, "verdict": rv, "conflict": w.get("conflict") is True, "note": one_line(w.get("note") or "")}
            else: it.remarks.append("The review does not count: it needs the name of the person in by, and a verdict")
        elif w is not None: it.remarks.append("The review cannot be read")
    return items, general


def report(ix, check_file, story_file, out):
    checks = load(check_file)
    if not isinstance(checks, dict): raise Problem("%s is not a check file" % check_file)
    js, _, _, problems, _ = story(story_file)
    if not js: raise Problem("%s cannot be used: %s. Run capmap story %s" % (story_file, "; ".join(problems), story_file))
    s = json.loads(js); asked = [(c["id"], c["text"]) for c in s["criteria"]]; name = slug(os.path.splitext(os.path.basename(story_file))[0]); mask = ix.secrets.mask
    before = dump(checks); items, general = judge(ix, checks, asked, True)
    if dump(checks) != before: write(check_file, dump(checks))
    two = re.sub(r"\.check\.json$", ".second.check.json", check_file)
    twice = two != check_file and os.path.isfile(two)
    if twice:
        try: second = load(two); second = second if isinstance(second, dict) else {}
        except Problem as e: general.append(str(e)); second = {}
        for i, x in judge(ix, second, asked, False)[0].items(): items[i].second = x
        both = [(a, a.second) for a in items.values() if a.judged and a.second.judged]
        if both and all(a.reason and a.reason == b.reason for a, b in both): general.append("The second run has the same words as the first, so it is a copy and does not count"); twice = False
    its = list(items.values()); tally = {}
    for i in its: k = "not judged" if not i.judged else "not proven" if i.unproven() and not i.stale and not i.reworded else i.shown(); tally[k] = tally.get(k, 0) + 1
    done = sum(bool(i.review) and not i.stale and not i.reworded for i in its); b = ["# " + one_line(s["title"]), "", "%s: %s." % (count(len(its), "criterion", "criteria"), ", ".join("%d %s" % (n, k) for k, n in tally.items())), ""]
    note = ["**%d of %d verdicts confirmed by a person.** The others are proposals." % (done, len(its)) if done < len(its) else "**Every verdict is confirmed by a person.**"]
    conflicts = sum(bool(i.review and i.review["conflict"]) for i in its); limited = sum(bool(i.limits) and i.shown().startswith("Exists") and not i.review for i in its); near = [i.id for i in its if i.nearby()]; remarks = sum(len(i.remarks) for i in its) + len(general)
    if conflicts: note.append("**%d in conflict with what the code does today.**" % conflicts)
    if limited: note.append("**%d %s only with limits: is that good enough?**" % (limited, "exists" if limited == 1 else "exist"))
    if near: note.append("**No evidence found, but nearby code quoted: %s. Is it a start?**" % ", ".join(near))
    if remarks: note.append("**capmap has %s, see below.**" % count(remarks, "remark"))
    b += [" ".join(note)] + (["", "Proposed by %s." % one_line(checks["judged_by"])] if isinstance(checks.get("judged_by"), str) else [])
    if twice:
        differ = [i for i in its if i.judged and i.second.judged and i.verdict != i.second.verdict]
        b += ["", "Two runs: they agree on %d of %d." % (sum(i.judged and i.second.judged and i.verdict == i.second.verdict for i in its), len(its)) + (" **Look first at %s.**" % ", ".join(i.id for i in differ) if differ else "")]
    if general: b += ["", "Remarks on the check file:", ""] + ["- " + mask(g) for g in general]
    b += ["", "| | Criterion | Verdict | Status |", "|---|---|---|---|"]
    for i in its:
        st = "Open" if not i.judged else "Story changed, check again" if i.reworded else "STALE, check again" if i.stale else "Confirmed by " + cell(i.review["by"]) if i.review else "Proposed" + ("" if not twice else ", one run only" if not i.second.judged else ", both runs agree" if i.verdict == i.second.verdict else ", **runs disagree**: " + i.second.verdict)
        b.append("| %s | %s | **%s**%s | %s |" % (i.id, cell(i.text), i.shown(), i.tag() + (", conflict" if i.review and i.review["conflict"] else ""), st + (", see remarks" if i.remarks else "")))
    for i in its:
        b += ["", "## %s: %s" % (i.id, i.shown()), "", "> " + i.text]
        if i.review: b += ["", "%s: **%s**%s" % (i.review["by"], i.review["verdict"], ". " + i.review["note"] if i.review["note"] else "")] + (["", "The proposal was: %s." % i.verdict] if i.verdict != i.review["verdict"] else [])
        if i.reason: b += ["", mask(i.reason)]
        if i.missing: b += ["", "**Missing:** " + mask(i.missing)]
        if i.limits: b += ["", "**Limits**, which the criterion does not mention:", ""] + ["- " + mask(x) for x in i.limits]
        if i.remarks: b += ["", "**Remarks by capmap:**", ""] + ["- " + mask(x) for x in i.remarks]
        if i.proof and i.verdict == "No evidence found": b += ["", "Nearest code, which does not do this, says the proposal:"]
        for e in i.proof:
            fence = "~~~~"; b += ["", "- `%s:%d`%s" % (e["file"], e["line"], " in `%s`" % e["code"] if e.get("code") else ""), "", "  " + fence] + ["  " + l for l in e["quote"].split("\n")] + ["  " + fence]
            if e.get("code") in ix.units and e["code"] not in ix.reached: b += ["", "  capmap found nothing that runs this code. Check that something does."]
        if i.flows: b += ["", "Flows:", ""] + ["- `%s` %s %s" % (f["id"], f["kind"], mask(f["trigger"])) for f in i.flows]
        if i.searched:
            b += ["", "Searched for:", ""]
            for w in i.searched[:10]: h = ix.search([w]); b.append("- %s: %s" % (mask(w), "nothing in the code" if not h else ", ".join("`%s` %s:%d" % (u.id, u.file, u.line) for u in h[:3]) + (" and %d more" % (len(h) - 3) if len(h) > 3 else "")))
        if twice and i.second.judged and i.second.verdict != i.verdict: b += ["", "**The second run says %s:** %s" % (i.second.verdict, mask(i.second.reason))] + ["- `%s:%d`" % (e["file"], e["line"]) for e in i.second.proof]
    p = os.path.join(out, "stories", name + ".report.md"); write(p, "\n".join(b) + "\n")
    head = "\n".join(b).split("\n## ")[0]; all_remarks = general + ["%s: %s" % (i.id, x) for i in its for x in i.remarks]
    return head + ("\n\nRecorded with %s:\n" % count(len(all_remarks), "remark") + "\n".join("  - " + mask(x) for x in all_remarks) if all_remarks else "") + "\n\nWrote " + p
