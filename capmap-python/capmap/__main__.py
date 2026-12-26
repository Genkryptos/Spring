"""capmap for Python. Run it with: python3 <this folder> <command>"""
import os, sys
if sys.version_info < (3, 9): sys.exit("capmap needs Python 3.9 or later.")
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.setrecursionlimit(10000)
import core
from reader import Reader

USAGE = """capmap for Python - map what plain Python code does, and check stories against it

  capmap index              read the code in this folder: flows, rules and exits
  capmap flows              list every flow
  capmap flow <id>          one flow with steps, rules and exits
  capmap search <words>     find code and the flows that use it
  capmap save <file|folder> check capability JSON against the code
  capmap delta <folder>     what changed since the capabilities in this folder were accepted
  capmap baseline <folder>  accept them: record the code as it is now
  capmap story <file>       check a story file and write it in the one structure capmap reads
  capmap report <check file> <story file>  record the verdicts, check their quotes and write the report

  --root <folder>   the repository, if not this folder
  --out <folder>    where the results go, if not capmap-out
  --rules <file>    your own rules.json"""


def main(a):
    opt, args = {"root": ".", "out": None, "rules": os.path.join(os.path.dirname(os.path.abspath(__file__)), "rules.json")}, []
    while a:
        x = a.pop(0)
        if x in ("-h", "--help", "help"): print(USAGE); return 0
        if x.startswith("--"):
            if x[2:] not in opt or not a: raise core.Problem("Unknown option, or no value for it: " + x)
            opt[x[2:]] = a.pop(0)
        else: args.append(x)
    if not args: print(USAGE); return 0
    cmd, rest = args[0], args[1:]
    need = {"index": 0, "flows": 0, "flow": 1, "search": 1, "save": 1, "delta": 1, "baseline": 1, "story": 1, "report": 2}
    if cmd not in need: raise core.Problem("Unknown command: %s\n\n%s" % (cmd, USAGE))
    if len(rest) < need[cmd]: raise core.Problem("Missing argument.\n\n" + USAGE)
    if cmd == "story": ok, text = core.story_command(rest[0]); print(text); return 0 if ok else 1
    root = os.path.abspath(rest[0] if cmd == "index" and rest else opt["root"]); out = opt["out"] or "capmap-out"
    if not os.path.isdir(root): raise core.Problem("Not a folder: " + root)
    ix = core.Index(Reader(root, core.load(opt["rules"])).read(), root)
    if cmd == "index": print(core.index(ix, out))
    elif cmd == "flows": print(core.flows(ix))
    elif cmd == "flow": print(core.flow(ix, rest[0]))
    elif cmd == "search": print(core.search(ix, rest))
    elif cmd == "save": ok, text = core.save(ix, rest[0]); print(text); return 0 if ok else 1
    elif cmd == "delta": print(core.delta(ix, rest[0]))
    elif cmd == "baseline": print(core.baseline(ix, rest[0]))
    elif cmd == "report": print(core.report(ix, rest[0], rest[1], out))
    return 0


try: sys.exit(main(sys.argv[1:]))
except core.Problem as e: print(e, file=sys.stderr); sys.exit(2)
except BrokenPipeError: os._exit(0)
