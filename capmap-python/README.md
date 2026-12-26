# capmap for Python

Maps what plain Python code does and checks stories against it: for each acceptance criterion, what exists, what to extend and what was not found, with an exact quote from the code as proof.

It is the same way of working as [capmap for Java](../capmap/README.md), in a folder of its own. It reads the code without running it and uses only the standard library.

## Set up with one command

In the top folder of your Python repository:

```
curl -fsSL https://raw.githubusercontent.com/Genkryptos/Spring/main/capmap-python/setup.sh | sh
```

It needs git and Python 3.9 or later. Nothing else is installed, on macOS, Linux, or Windows with Git Bash or WSL. It puts capmap in `~/.capmap/python/`, copies the skills to `.claude/skills/`, where both Claude Code and GitHub Copilot find them, and adds `capmap-out/` to `.gitignore`. Run it again to update. A `brd` skill that is already there is kept. [setup.sh](setup.sh) is short, so you can read it first.

If you have this repository already, `sh capmap-python/setup.sh /path/to/your/repo` does the same without downloading it.

The skills have the same names in every version of capmap. In a repository with several languages, run the setup in the folder of each one, such as `backend/` and `frontend/`, and open that folder.

Then, in Claude Code or Copilot:

1. **Once per release:** ask it to "run releaseinit for the orders area", or type `/releaseinit orders` in Claude Code.
2. **For each story:** paste the acceptance criteria and ask "check this against the code". `brd` makes the story file, `review-brd` reviews it, `check-story` checks it and writes the report.

Commit `.claude/skills/`, `capabilities/` and `checks/`. Do not commit `capmap-out/`: it holds copies of the code.

The skills are plain instructions, so they work with any AI model that can read files, write a file and run a command. To use your own `brd` skill, replace `.claude/skills/brd/SKILL.md` and keep the structure `{"title": "...", "criteria": [{"id": "AC1", "text": "..."}]}`. `capmap story` checks it.

## Commands

`capmap` stands for `$HOME/.capmap/python/capmap.sh`. In PowerShell it is `python "$HOME/.capmap/python/capmap"`.

| Command | What it does |
|---|---|
| `capmap index` | writes `capmap-out/report.md`, a list of all flows, and one file for each flow |
| `capmap flows`, `capmap flow <id>` | list the flows, or show the steps, rules and exits of one |
| `capmap search <words>` | finds code and the flows that use it |
| `capmap story <file>` | checks a story file and writes it in the one structure |
| `capmap report <check file> <story file>` | records the verdicts, checks every quote and writes the report |
| `capmap save <folder>` | checks capability files: `OK`, `STALE` or `REJECTED` |
| `capmap baseline <folder>`, `capmap delta <folder>` | record the code as it is now, and show what changed since then |

Every command reads the code again, so the result is never out of date. A project with 20,000 lines takes under a second, one with 250,000 lines about ten.

## What it finds

A flow starts where something starts the code:

| Kind | Example |
|---|---|
| `COMMAND` | an entry in `pyproject.toml`, `setup.cfg` or `setup.py`, an `argparse` subcommand, a `click` or `typer` command |
| `SCRIPT` | `if __name__ == "__main__"`, `__main__.py`, or a file that runs something |
| `PUBLIC` | what a package offers to others in `__all__` or its `__init__.py` |

For each flow capmap follows the calls and collects **rules** (conditions that return or raise, `assert`, required arguments and choices) and **exits** (database, HTTP, files, processes, mail, queues). What it is not sure of is marked `POSSIBLE`. What it cannot follow is listed under `gaps`. Which calls count as exits is in [rules.json](capmap/rules.json). Copy it, add your own clients, and pass it with `--rules`.

A story check does not depend on flows: a quote can come from any file of the repository.

## Not covered

- Frameworks such as Django, Flask, FastAPI and Celery. capmap says so when it finds one: their routes, tasks and models are not listed as flows. What they call can still be searched and quoted.
- Calls that are decided at run time, such as `getattr(obj, name)()`, and objects whose type the code does not show
- Notebooks, and code in other languages
- Secrets are masked by the name next to them and by known shapes, such as private keys. A secret in a variable with an ordinary name is not found, so look at the first flow files of a new repository before you share them.

## Test

```
python3 test/shared.py
```

It needs Python 3.9 or later. `--accept` takes over a changed result for the sample, after you have read the difference. `test/shared.py` is the same file in both versions, and `core` does the same in both: change both.
