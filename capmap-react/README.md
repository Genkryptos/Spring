# capmap for React

Maps what React code does and checks stories against it: for each acceptance criterion, what exists, what to extend and what was not found, with an exact quote from the code as proof.

It is the same way of working as [capmap for Java](../capmap/README.md), in a folder of its own. It reads TypeScript and JavaScript, with function and class components, without running or building the project. `node_modules` is not needed.

## Set up with one command

In the top folder of your React repository:

```
curl -fsSL https://raw.githubusercontent.com/Genkryptos/Spring/main/capmap-react/setup.sh | sh
```

It needs git and Node.js 18 or later with npm, which fetches one package, the TypeScript compiler, on macOS, Linux, or Windows with Git Bash or WSL. It puts capmap in `~/.capmap/react/`, copies the skills to `.claude/skills/`, where both Claude Code and GitHub Copilot find them, and adds `capmap-out/` to `.gitignore`. Run it again to update. A `brd` skill that is already there is kept. [setup.sh](setup.sh) is short, so you can read it first.

If you have this repository already, `sh capmap-react/setup.sh /path/to/your/repo` does the same without downloading it.

The skills have the same names in every version of capmap. In a repository with several languages, run the setup in the folder of each one, such as `backend/` and `frontend/`, and open that folder.

Then, in Claude Code or Copilot:

1. **Once per release:** ask it to "run releaseinit for the orders area", or type `/releaseinit orders` in Claude Code.
2. **For each story:** paste the acceptance criteria and ask "check this against the code". `brd` makes the story file, `review-brd` reviews it, `check-story` checks it and writes the report.

Commit `.claude/skills/`, `capabilities/` and `checks/`. Do not commit `capmap-out/`: it holds copies of the code.

The skills are plain instructions, so they work with any AI model that can read files, write a file and run a command. To use your own `brd` skill, replace `.claude/skills/brd/SKILL.md` and keep the structure `{"title": "...", "criteria": [{"id": "AC1", "text": "..."}]}`. `capmap story` checks it.

## Commands

`capmap` stands for `$HOME/.capmap/react/capmap.sh`. In PowerShell it is `node "$HOME/.capmap/react/capmap.mjs"`.

| Command | What it does |
|---|---|
| `capmap index` | writes `capmap-out/report.md`, a list of all flows, and one file for each flow |
| `capmap flows`, `capmap flow <id>` | list the flows, or show the steps, rules and exits of one |
| `capmap search <words>` | finds code and the flows that use it |
| `capmap story <file>` | checks a story file and writes it in the one structure |
| `capmap report <check file> <story file>` | records the verdicts, checks every quote and writes the report |
| `capmap save <folder>` | checks capability files: `OK`, `STALE` or `REJECTED` |
| `capmap baseline <folder>`, `capmap delta <folder>` | record the code as it is now, and show what changed since then |

Every command reads the code again, so the result is never out of date. A project with 600 files takes about four seconds.

## What it finds

A flow starts where something starts the code:

| Kind | Example |
|---|---|
| `ROUTE` | a page of React Router: `<Route path="/orders">` or an entry of `createBrowserRouter`, with `lazy` pages too |
| `EVENT` | what a click, a submit or another event does: `OrderForm: onSubmit <form>`. Handlers that are passed down through components are followed |
| `START` | the file that puts the app on the page |
| `PUBLIC` | what a component library exports, if there are no pages |

For each flow capmap follows the calls and collects **rules** (conditions that return or throw, `required`, `min` and other limits of an input, `disabled`, what is shown only under a condition, `zod` and `yup` checks) and **exits** (HTTP, GraphQL, browser storage, navigation, dispatched actions). What it is not sure of is marked `POSSIBLE`. What it cannot follow is listed under `gaps`. Which calls count as exits is in [rules.json](capmap/rules.json). Copy it, add your own clients, and pass it with `--rules`.

A story check does not depend on flows: a quote can come from any file of the repository.

## Not covered

- Pages of Next.js, Remix, TanStack Router and other routers. capmap says so when it finds one. Events and the code behind them are still listed.
- Events sent as text, such as `send("CREATE")` to a state machine: the machine is found, but not which of its steps runs
- Server code in the same repository: it can be searched and quoted, but no flow starts there
- Plain JavaScript or TypeScript projects without React: only what they export
- Vue, Angular and Svelte
- Secrets are masked by the name next to them and by known shapes, such as private keys. A secret in a variable with an ordinary name is not found, so look at the first flow files of a new repository before you share them.

## Test

```
npm install --prefix capmap
python3 test/shared.py
```

It needs Python 3.9 or later. `--accept` takes over a changed result for the sample, after you have read the difference. `test/shared.py` is the same file in both versions, and `core` does the same in both: change both.
