"""The tests that are the same for capmap-python and capmap-react: python3 test/shared.py [--accept]
Both folders have this file, word for word, and sample.json says what differs."""
import glob, json, os, re, shutil, subprocess, sys, tempfile

HERE = os.path.dirname(os.path.abspath(__file__)); TOP = os.path.dirname(HERE)
CFG = json.load(open(os.path.join(HERE, "sample.json"), encoding="utf-8"))
TMP = tempfile.mkdtemp(); RUN = [CFG["run"], os.path.join(TOP, "capmap", CFG["file"])]
if CFG["run"] == "python3": RUN[0] = sys.executable
bad = 0


def cap(*args, cwd=None):
    p = subprocess.run([*RUN, *args], cwd=cwd or REPO, capture_output=True, text=True, encoding="utf-8")
    if "Traceback" in p.stderr or "    at " in p.stderr: print(p.stderr); sys.exit("FAIL: capmap crashed: " + " ".join(args))
    return p.returncode, p.stdout + p.stderr
def read(p): return open(os.path.join(REPO, p), encoding="utf-8").read()
def put(p, s):
    p = os.path.join(REPO, p); os.makedirs(os.path.dirname(p), exist_ok=True)
    open(p, "w", encoding="utf-8", newline="").write(s if isinstance(s, str) else json.dumps(s, indent=2))
def edit(p, a, b): s = read(p); assert s.count(a) == 1, (p, a); put(p, s.replace(a, b))
def fresh():
    global REPO
    REPO = tempfile.mkdtemp(dir=TMP) + "/app"; shutil.copytree(os.path.join(TOP, "sample"), REPO)
def test(name, *checks):
    """checks: pairs of what must be true and what to show if it is not"""
    global bad
    wrong = [str(show) for ok, show in checks if not ok]
    print(("FAIL: " if wrong else "PASS: ") + name)
    for w in wrong: print("    " + w.replace("\n", "\n    "))
    bad += bool(wrong)
def has(text, *parts): return [(p in text, f"expected: {p}\n{text}") for p in parts]
def flows(out="capmap-out"): return {f["trigger"]: f for f in (json.load(open(p, encoding="utf-8")) for p in glob.glob(f"{REPO}/{out}/flows/*.json"))}


# ---- flows ----
fresh(); code, text = cap("index"); fl = flows(); lines = [re.sub(r"\n\nWrote.*", "", text)]
for t, f in sorted(fl.items(), key=lambda x: (x[1]["kind"], x[0])):
    lines.append(f"\n{f['id']} {f['kind']} {t}")
    lines += [f"  {s['code']} | {s['via']} {s.get('confidence', '')} {s['hash']}".rstrip() for s in f["steps"]]
    lines += [f"  {k}: " + ", ".join(str(v) for a, v in x.items() if a != "evidence") + f" @{x['evidence']['line']}" for k in ("rules", "exits") for x in f[k]]
    lines += [f"  gap: {g['text']} @{g['line']}" for g in f.get("gaps", [])] + [f"  starts: {x['trigger']}" for x in f.get("triggers_flows", [])]
lines += ["", *re.findall(r"^- `.*", read("capmap-out/report.md"), re.M)]
got, want = "\n".join(lines) + "\n", os.path.join(HERE, "expected.txt")
if "--accept" in sys.argv: open(want, "w", encoding="utf-8").write(got); print("Expected results updated"); sys.exit()
open(f"{TMP}/got", "w", encoding="utf-8").write(got)
diff = subprocess.run(["diff", "-u", want, f"{TMP}/got"], capture_output=True, text=True).stdout
test("every flow, step, rule and exit of the sample is as expected", (not diff, diff))

everything = "".join(open(p, encoding="utf-8").read() for p in glob.glob(f"{REPO}/capmap-out/**/*.*", recursive=True)) + "".join(cap(*c)[1] for c in (["flows"], ["search", "token"]))
test("secrets are masked, also where another line repeats them", ("t0ken" not in everything, "the token is in the output"), ("[MASKED]" in everything, "nothing was masked"))

c = CFG
one = fl[c["trigger"]]; r = cap("flow", one["id"][:5]); s = cap("search", *c["search"])
test("flow and search find code", (json.loads(r[1]) == one, r), *has(s[1], c["found"], one["id"]), (cap("flow", "zzzz")[0] == 2, "an unknown flow must be an error"))

# ---- capabilities, stale, delta ----
rule = next(x for x in one["rules"] if x["evidence"].get("quote") == c["quote"]); ev = rule["evidence"]
good = dict(id="place-order", name="Place an order", description="A customer places an order.", actor="Customer", flows=[one["id"]],
            rules=[dict(text="An order above the limit is refused.", evidence=[dict(ev, line=1)])], effects=[])
def capa(**kw): put("capabilities/place-order.json", {**good, **kw}); return cap("save", "capabilities")
ok = capa()
bad_quote = capa(rules=[dict(text="x", evidence=[dict(ev, quote="amount > 12345678")])])
elsewhere = capa(rules=[dict(text="x", evidence=[dict(ev, code=c["other"])])])
nested = capa(rules=[dict(text="x", evidence=[x["evidence"] for x in fl[c["nested"]["trigger"]]["rules"] if x["evidence"].get("quote") == c["nested"]["quote"]])]) if "nested" in c else ok
odd = capa(extra=1, flows=["nope"], name="")
put("capabilities/place-order.json", "{"); broken = cap("save", "capabilities")
test("save accepts what holds and refuses what does not", (ok[0] == 0 and ok[1].startswith("OK "), ok), (bad_quote[0] == 1, bad_quote), *has(bad_quote[1], "REJECTED", "the quote is not in"),
     *has(elsewhere[1], "REJECTED", f"not in {c['other']}"), (nested[0] == 0, nested), *has(odd[1], "unknown: extra", "name is empty"), *has(broken[1], "REJECTED", "not valid JSON"))

capa(); base = cap("baseline", "capabilities"); nothing = cap("delta", "capabilities")
s = read(c["src"]); put(c["src"], s.replace("\n", "\r\n") if CFG["run"] == "python3" else "\n\n" + s.replace("  ", "    ")); spacing = cap("delta", "capabilities"); put(c["src"], s)
edit(c["src"], *c["add"]); new = cap("delta", "capabilities"); put(c["src"], s)
edit(c["near_src"], *c["near"]); near = cap("delta", "capabilities"); put(c["near_src"], read(c["near_src"]).replace(c["near"][1], c["near"][0]))
edit(c["src"], *c["change"]); redo = cap("delta", "capabilities"); stale = cap("save", "capabilities"); refused = cap("baseline", "capabilities")
test("delta shows what changed, and only that", (base[0] == 0, base), *has(nothing[1], "Nothing changed"), *has(spacing[1], "Nothing changed"), *has(new[1], "NEW ", c["new"]), ("REDO" not in new[1], new),
     *has(near[1], "CHECK ", "changed: " + c["near_code"]), ("REDO" not in near[1], near), *has(redo[1], "REDO ", "changed: " + ev["code"]), *has(stale[1], "STALE "), (stale[0] == 1, stale), (refused[0] == 2, refused))

# ---- story files ----
fresh(); put("s/Loose File.json", '\ufeff{"source":"BRD 7","criteria":[{"text":"Buyers  get\\na mail","prio":1},"Refunds are TBD",{"text":"third","id":"AC 9"},{"id":7,"text":"Third"},{"id":"AC4","text":"last \\"ü\\""}]}')
loose = cap("story", "s/Loose File.json"); once = read("s/Loose File.json"); again = cap("story", "s/Loose File.json")
want = dict(title="loose-file", criteria=[dict(id=i, text=t) for i, t in (("AC1", "Buyers get a mail"), ("AC2", "Refunds are TBD"), ("AC-9", "third"), ("7", "Third"), ("AC4", 'last "ü"'))])
checks = [(once == json.dumps(want, indent=2, ensure_ascii=False) + "\n", once), (read("s/Loose File.json") == once and "CHANGED" not in again[1], again), (loose[0] == 0, loose)]
checks += has(loose[1], 'field "source"', 'AC1: left out the field "prio"', "no usable id, now AC2", 'id "AC 9" is now AC-9', "AC2 has an open point", "7 says the same as AC-9", "5 criteria")
for given, say in (("Buyers get a mail", "not valid JSON"), ('{"acs":["x"]}', "no list called"), ('{"criteria":[]}', "is empty"), ('{"criteria":[{"id":"A","text":"x"},{"id":"A","text":"y"}]}', "two criteria are called A"), ('{"criteria":[{"id":"A","text":" "}]}', 'A has no "text"')):
    put("s/bad.json", given); x = cap("story", "s/bad.json"); checks += [(x[0] == 1 and read("s/bad.json") == given, x), *has(x[1], "PROBLEM", say, "NOT READY")]
test("every story file gets the one structure, or is refused unchanged", *checks)
brd = re.search(r"```json\n(.*?)```", open(f"{TOP}/skills/brd/SKILL.md", encoding="utf-8").read(), re.S)[1]; put("s/brd.json", brd); x = cap("story", "s/brd.json")
test("the structure in the brd skill is read as it is", (x[0] == 0 and "CHANGED" not in x[1], x))

# ---- report ----
story = dict(title="Orders", criteria=[dict(id=f"AC{n}", text=f"Criterion {n} | with a pipe") for n in range(1, 11)]); put("orders.json", story)
q = dict(file=c["src"], quote=c["quote"], line=1)
def item(n, verdict, **kw): return dict(id=f"AC{n}", verdict=verdict, reason=f"Reason {n}", review=None, **kw)
first = [item(1, "Exists", evidence=[dict(q)], limits=["Only on weekdays."], flows=[one["id"]]), item(2, "Extend", evidence=[dict(q)]), item(3, "No evidence found", searched=["gift card", c["search"][0]]),
         item(4, "Exists", evidence=[dict(q, quote="this is not in the code")]), item(5, "New", searched=["x"]), item(6, "No evidence found", searched=["x"], evidence=[dict(file=c["src"], quote=c["dead_quote"])]),
         item(7, "Exists", evidence=[dict(file="README.md", quote="orders above the limit are refused"), dict(file=c["test"], quote=c["test_quote"]), dict(file="../../x", quote="something else"), *[dict(file=c["src"], quote=k) for k in c["comments"]], dict(file=c["secret_src"], quote=c["secret_quote"])]),
         item(8, "Maybe"), item(9, "Can't tell"), dict(id="AC77", verdict="Exists")]
chk = "checks/orders.check.json"; put(chk, dict(story="orders", judged_by="A model", criteria=first)); x = cap("report", chk, "orders.json"); rep = read("capmap-out/stories/orders.report.md"); saved = json.loads(read(chk))
e = saved["criteria"][0]["evidence"][0]
test("the report records everything and says what does not hold", (x[0] == 0, x), (e["line"] == ev["line"] and e["code"] == ev["code"] and e["hash"] == ev["hash"] and "key" in saved["criteria"][0], e),
     *has(rep, "**Exists**, with limits", "## AC2: Extend", '"missing" does not say', "**Exists, not proven**", "the quote is not in", 'Only a person can say "New"', "**No evidence found**, nearby code", "nothing that runs this code",
          "documentation, a test", "is not a file in this repository", "contains a secret", '"Maybe" is not a verdict', "**Not judged**", "AC77 is not a criterion", "gift card: nothing in the code", "Proposed by A model", "Criterion 1 \\| with", "0 of 10 verdicts confirmed", "- Only on weekdays."),
     (rep.count("quotes a comment") == len(c["comments"]), rep),
     ("t0ken" not in rep + read(chk), "a secret is in the report or the check file"))

saved["criteria"][0]["review"] = dict(by="Pat", verdict="Extend", conflict=True, note="Seen."); saved["criteria"][1]["review"] = dict(verdict="Exists"); put(chk, saved)
two = [item(1, "Extend", evidence=[dict(q)], missing="x"), item(3, "No evidence found", searched=["x"])]; two[0]["reason"] = "Other words"; put("checks/orders.second.check.json", dict(criteria=two))
cap("report", chk, "orders.json"); rep = read("capmap-out/stories/orders.report.md"); put("checks/orders.second.check.json", dict(criteria=saved["criteria"])); cap("report", chk, "orders.json"); copy = read("capmap-out/stories/orders.report.md")
test("reviews and a second run are shown", *has(rep, "Confirmed by Pat", "**Extend**, conflict", "The proposal was: Exists", "1 in conflict", "The review does not count", "they agree on 1 of 10", "Look first at AC1", "one run only", "both runs agree"), *has(copy, "it is a copy"), ("Two runs" not in copy, copy))

os.remove(f"{REPO}/checks/orders.second.check.json"); s = read(c["src"]); edit(c["src"], *c["change"]); story["criteria"][8]["text"] = "Another wish"; put("orders.json", story); cap("report", chk, "orders.json"); rep = read("capmap-out/stories/orders.report.md"); put(c["src"], s)
put(chk, read(chk).replace(ev["hash"], "0" * 16)); cap("report", chk, "orders.json"); old = read("capmap-out/stories/orders.report.md")
test("a verdict goes stale when the code or the story changes", *has(rep, "STALE, check again", "Story changed, check again"), *has(old, "the code changed after it was judged"))

# ---- skills ----
checks = []; usage = cap("--help")[1]
for p in sorted(glob.glob(f"{TOP}/skills/*/SKILL.md")):
    s = open(p, encoding="utf-8").read(); n = os.path.basename(os.path.dirname(p)); d = re.search(r"^description: (.*)", s, re.M)
    checks += [(s.startswith("---\n") and f"\nname: {n}\n" in s and d and len(d[1]) <= 1024, f"{n} cannot be loaded as a skill"), (n == "brd" or c["skill_run"] in s, f"{n} does not say how to run capmap")]
    checks += [(f"  capmap {x}" in usage, f"{n} uses the unknown command capmap {x}") for x in set(re.findall(r"`capmap ([a-z]+)", s))]
for other in ("capmap/skills/brd/SKILL.md", "capmap-python/test/shared.py", "capmap-react/test/shared.py"):
    a, b = os.path.join(TOP, "..", other), os.path.join(TOP, other.split("/", 1)[1])
    if os.path.exists(a): checks.append((open(a).read() == open(b).read(), f"{other} must be the same in every version of capmap"))
test("skills can be loaded and use commands that exist", (len(checks) > 10, "skills are missing"), *checks)

# ---- setup ----
home = f"{TMP}/home"; os.mkdir(home); fresh(); put(".gitignore", "node_modules"); put(".claude/skills/brd/SKILL.md", "my own"); env = {**os.environ, "HOME": home, "npm_config_cache": os.environ.get("npm_config_cache") or os.path.expanduser("~/.npm")}
def setup(where): p = subprocess.run(["sh", f"{TOP}/setup.sh", where], env=env, capture_output=True, text=True); return p.returncode, p.stdout + p.stderr
a, b = setup(REPO), setup(REPO); os.mkdir(f"{TMP}/empty"); none = setup(f"{TMP}/empty")
kept = read(".claude/skills/brd/SKILL.md"), read(".gitignore"); put(".claude/skills/releaseinit/SKILL.md", "`~/.capmap/other/`"); taken = setup(REPO)
put("s/a bad story.json", "text")      # an AI keeps the command in a variable, which zsh does not split into words
runs = [(sh, *(subprocess.run([sh, "-c", f'C="{c["skill_run"]}"; $C {x}'], cwd=REPO, env=env, capture_output=True, text=True) for x in ("--help", "story 's/a bad story.json'"))) for sh in ("sh", "bash", "zsh") if shutil.which(sh)]
test("setup installs, can run again, and keeps what is yours", (a[0] == 0 and b[0] == 0, a + b), (kept == ("my own", "node_modules\ncapmap-out/\n"), kept), (os.path.exists(f"{REPO}/.claude/skills/check-story/SKILL.md"), "no skills"),
     (none[0] == 1, none), (taken[0] == 1 and "another language" in taken[1], taken), *[(r.returncode == 0 and "capmap report" in r.stdout and "PROBLEM" in miss.stdout and miss.returncode == 1, f"{sh}: the command in the skills does not work from a variable: {r.stderr}{miss.stdout}{miss.stderr}") for sh, r, miss in runs])

shutil.rmtree(TMP); sys.exit(1 if bad else 0)
