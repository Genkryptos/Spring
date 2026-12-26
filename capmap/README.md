# capmap

Maps what a Java codebase does: every entry point, the code it runs, the business rules on the way, and where it ends (database, event, HTTP call, cache).

Phase 1 is the code index. It uses no AI, so the same code always gives the same result. Phase 2 adds capabilities: descriptions in business words, written by an AI assistant, checked against the code by capmap and reviewed by a person. Phase 3 checks a story against both: what exists, what to extend and what was not found.

## Set up with one command

In the top folder of your Java repository:

```
curl -fsSL https://raw.githubusercontent.com/Genkryptos/Spring/main/capmap/setup.sh | sh
```

It needs git, Maven and JDK 17 or later, on macOS, Linux, or Windows with Git Bash or WSL. It builds capmap, puts the jar and a small launcher, `capmap.sh`, in `~/.capmap/`, copies the skills to `.claude/skills/`, where both Claude Code and GitHub Copilot find them, and adds `capmap-out/` to `.gitignore`. Run it again to update. A `brd` skill that is already there is kept. [setup.sh](setup.sh) is short, so you can read it first.

If you have this repository already, `sh capmap/setup.sh /path/to/your/repo` does the same without downloading it.

For other languages there are [capmap for plain Python](../capmap-python/README.md) and [capmap for React](../capmap-react/README.md), each with its own command.

Then, in Claude Code or Copilot:

1. **Once per release:** ask it to run the `releaseinit` skill, for example "run releaseinit for the orders area". In Claude Code you can type `/releaseinit orders`. It collects the libraries, indexes the code and describes that area. A person reviews the result.
2. **For each story:** paste the acceptance criteria and ask "check this against the code". The `brd` skill puts them into a story file, `review-brd` reviews it, and `check-story` checks it against the code. If you have that file already, ask "check story.json against the code".

Commit `.claude/skills/`, so your team has the skills too. Each person still runs the command once, for the jar.

Commit `capabilities/`, with the baseline file in it. Run `releaseinit` again for each release: it then works only on what changed, also in a fresh clone on another computer.

## Build

Needs JDK 17 or later and Maven.

```
mvn package
./test.sh
```

## Use

```
java -jar target/capmap.jar index /path/to/repo --classpath "/tmp/libs/*"
java -jar target/capmap.jar flows
java -jar target/capmap.jar flow 7f50305a53
java -jar target/capmap.jar search transfer limit
java -jar target/capmap.jar story story.json
java -jar target/capmap.jar save capabilities/
java -jar target/capmap.jar report checks/story.check.json story.json
```

Results go to `capmap-out/`:

- `report.md`: all flows, unexplained code, unresolved calls
- `flows/*.json`: one file per flow with rules, exits and source, ready to give to an AI assistant
- `graph.db`: SQLite with `code_index`, `code_edge`, `flow`, `flow_step`, `flow_exit`, `signal`, and a copy of the saved capabilities

## Get accurate results

1. Build the target project first, so generated sources (OpenAPI, MapStruct) exist.
2. Collect its libraries and pass them. Without them capmap still runs, but marks some calls as possible or unresolved.

   ```
   mvn dependency:copy-dependencies -DoutputDirectory=/tmp/libs
   ```

   The `releaseinit` skill does this for Maven, with several modules too, and for Gradle.

3. Compare with the running app. Save `/actuator/mappings` to a file, then:

   ```
   java -jar target/capmap.jar verify mappings.json
   ```

   Any `MISSED` line is an endpoint capmap did not find.

## Large systems

- **A call with many implementations** (more than 8, `follow.max` in the rules) is not followed, because it would put half of the system into every flow. Each implementation that does something is a flow of kind `HANDLER`, and the flow that calls it lists them under `one_of_many`.
- **A flow is cut** at 600 steps (`flow.max.steps`). The nearest and most certain steps, and those with a rule or a database call, stay, and `left_out` says how many are missing. Code that is then in no other flow gets a flow of kind `PART`.
- **Generated protobuf code** is treated like a library. An implementation of a gRPC service is an entry point.

## Flow ids

An id such as `7f50305a53` comes from the flow's kind, trigger and entry method, so it stays the same when other code is added, moved within a file, or given a new parameter. It changes if the trigger, class or method is renamed.

## Capabilities

A capability file describes one feature and quotes the code that proves it. `skills/extract-capability` teaches an AI assistant to write one from a flow file, and `skills/check-story` to check a story. They work with any AI model: plain instructions that need only a tool that can search files, write a file and run a command. GitHub Copilot and Claude Code both find them in `.claude/skills`, so install them once (see Quick start). In another tool, tell the model to read and follow `.claude/skills/check-story/SKILL.md`.

Ask in plain words, such as "check story.json against the code". In Claude Code you can also type `/check-story story.json`. Do not copy the skills to `.github/skills` as well, or Copilot sees them twice.

Keep the files in Git, in `capabilities/`, in the same private repository as the code: they quote it. They are the source of truth; `graph.db` only holds a copy.

`capmap save <file>` checks a file and loads it. `capmap save <folder>` loads every `.json` file in the folder and removes capabilities whose file is gone, unless a file was rejected. The exit code is 1 if anything is rejected.

| Result | Meaning |
|---|---|
| `OK` | every quote is inside the method or field it names, and that code belongs to a listed flow |
| `STALE` | loaded, but the code has changed since. Not proof until it is extracted again |
| `REJECTED` | not loaded. The method, flow or quote does not exist, or the file is malformed |

### Working only on what changed

`capmap baseline <folder>` records how the code looked when the capabilities in this folder were accepted. It writes `capmap-baseline.tsv` there: ids and hashes of flows and methods, no source. Commit it with them. It refuses while a capability is stale or rejected.

`capmap delta <folder>` compares the code with it, without needing the older index:

| | Meaning |
|---|---|
| `REDO` | the quoted code of a capability changed or is gone |
| `CHECK` | every quote still holds, but other code in the flow changed. The methods are listed |
| `SHARED` | changed code that runs in more than 20 flows, such as a cache. It is listed once, with the capabilities that use it |
| `NEW` | flows that no capability describes and that were not there before |
| `GONE` | flows that no longer exist |
| `CHANGED` | the flow changed, but no capability describes it |

`capmap index` does nothing if no code, library, rule or capmap itself changed since the last run. Otherwise it reads all the code again, because one changed class can alter flows that start elsewhere.

`capmap index` checks loaded capabilities again and lists stale ones on screen and in `report.md`. Spacing is ignored, so moving or reformatting code does not make evidence stale, and `save` corrects the line number in its copy.

Evidence in a capability can point to a method, `shop.OrderService#place(Order)`, or to a field with validation annotations, `shop.Order#amount`. Only that code is watched: a change in another method it calls does not make it stale.

## Check a story

The `check-story` skill does this with an AI assistant:

1. It reads a story file with separate criteria. capmap itself does not split stories:

   ```json
   { "title": "Voucher rules", "criteria": [{ "id": "AC1", "text": "A shopper can claim a voucher." }] }
   ```

   The `brd` skill makes this file from any text. It is a folder of its own, `skills/brd/`, so that you can put in your own: replace `.claude/skills/brd/SKILL.md` in your repository, keep `name: brd`, and write the same structure.

   Whoever made the file, it is reviewed before the handover. The `review-brd` skill compares it with the original text. Then `capmap story <file>` makes sure of the structure. It always writes the same fields in the same order, and it needs no index:

   | Output | Meaning |
   |---|---|
   | `READY` | the file is in the one structure. The exit code is 0 |
   | `CHANGED` | put right without guessing: a missing title or id, a sign in an id that is not allowed, an extra field that was left out |
   | `LOOK AT` | does not stop anything: two criteria say the same, or one has an open point such as TBD |
   | `PROBLEM` | someone has to solve it: no valid JSON, no criteria, a criterion without text, the same id twice. The file is not changed, and the exit code is 1 |

2. The assistant searches the repository freely and judges what each criterion asks for in `checks/<story>.check.json`. `skills/check-story/SKILL.md` has the format.
3. `capmap report checks/<story>.check.json <story file>` checks every quote and writes the report.
4. A person reads the report, opens the quoted code and fills in `review`. Then run `report` again.

A quote can come from any text file of the repository: Java, SQL, settings, XML, scripts. Give `file`, `quote` and, if the quote occurs more than once, `line`. `report` adds the `key` of the criterion and a `hash` of the code to the check file, so commit that file. The hash decides when a verdict becomes stale:

| Quote from | Stale when |
|---|---|
| a Java method or validated field | that method or field changes. `report` adds its name as `code` |
| `.properties` or YAML | the quoted setting, or a YAML key above it, changes |
| any other file | anything in the file changes |

Not counted as evidence: documentation, test code, build output, the story and check files, `capabilities/`, files outside the repository, and quotes that contain a secret. Quotes are checked against the files as they are now, but `code` against the index, so run `capmap index` first.

`report` shows where the words in `searched` occur in the application, so that the reviewer can judge the search.

`capmap match <story file>` is optional. It suggests flows for each criterion. It needs code words to be useful, in `capmap-out/stories/<story>.words.json`, such as `{"AC1": ["coupon", "limit"]}`. In a comparison on two open source projects, AI assistants found the answers just as well by searching freely.

`report` records; it does not refuse. It always writes the report, with everything that was said, and adds a remark where something does not hold:

| What it finds | What the report shows |
|---|---|
| `Exists` or `Extend`, but no quote that is really in the code | the verdict, marked `not proven`, and why |
| `Exists`, but one of its demands has no quote that holds | the same, and which demand it is |
| `limits` on something that exists | `Exists`, with limits, and the list of them |
| a `verdict` that does not follow from the `demands` | the verdict that follows, with a remark |
| `No evidence found`, with a quote that holds | the verdict, marked `nearby code` |
| the quoted code changed | `Can't tell`, `STALE`, even if a person had confirmed it |
| the wording of the criterion changed | `Can't tell`, `Story changed` |
| no verdict for a criterion | `Not judged` |
| `New` from the assistant | `No evidence found`; only a person can say `New`, in `review` |
| evidence added after a review | the review stands, with a remark that the person may not have seen it |
| `Extend` without `missing`, `No evidence found` without `searched` | the verdict, with a remark |

### Verdicts, limits and nearby code

The AI model judges, capmap records and checks. The skill gives it four short definitions and no more: rules that helped on one repository led to wrong verdicts on the next.

| Verdict | When |
|---|---|
| `Exists` | every demand is met by code that is quoted |
| `Extend` | some demands are met, or the feature is there but behaves differently |
| `No evidence found` | a search found nothing that does this |
| `Can't tell` | the code cannot answer it, or the criterion is too vague |

A condition that the criterion does not mention, such as "only if archiving is switched on", goes in `limits`. It does not lower the verdict: the report says `Exists`, with limits, and a person decides whether that is good enough.

`No evidence found` with a quote that holds is shown as `nearby code`, at the top of the report too. It is often code that nothing calls yet, so a person decides whether the feature must be built or finished.

Check files that list `demands` instead of a `verdict` still work. `report` adds them up: all `yes` is `Exists`; any `partly`, or `yes` next to `no`, is `Extend`; all `no` is `No evidence found`; anything else is `Can't tell`.

### Two runs

An AI model can answer differently the next time. If a second, independent run is recorded in `checks/<story>.second.check.json`, in the same format, `report` reads both and marks each criterion as `both runs agree` or `runs disagree`, and lists the ones to check first. The verdicts shown stay those of the first run, and reviews go in the first file only. Without a second file nothing changes.

Agreement is a hint about where to look, not proof: two runs can make the same mistake. In a small test (32 criteria, one model, two runs), 20 of the 21 verdicts that agreed were right, and 3 of the 11 first verdicts that did not. A second run costs as much as the first.

It stops only if a file cannot be read, or if there is no index or story to work with. `conflict` in a review marks a criterion that contradicts what the code does on purpose today.

capmap cannot tell who filled in `review`. Look at the Git history of the check file if that matters.

The story is not stored in `graph.db`, but the files in `capmap-out/stories/` contain the text of its criteria. Do not commit `capmap-out/`.

## Secrets

Secret values in Java code become `[MASKED]` before the code is read, so they do not reach the flow files, `report.md` or `graph.db`. What counts as a secret is set by the `secret.*` rules: variables, setters, keys and method parameters with names such as password, and known shapes such as JWTs, private keys and passwords in URLs.

This is a safety net, not a guarantee. A secret in a variable with an ordinary name, such as `x = "hunter2"` or `encoder.encode("hunter2")`, is not found. Check the first flow files of a new repository before sharing them. In files other than Java, capmap goes by the name of the setting, tag or column next to the value, so `insert into users values ('x', 'hunter2')` in an SQL script is not recognised. Because hashes are made after masking, changing only a secret's value does not make evidence stale.

## Entry points Spring never starts

A method with `@Scheduled`, `@GetMapping` and so on is a flow only if Spring creates its class: through an annotation such as `@Component`, a project annotation built on one, a `@Bean` method, or `@Import`. Others are listed in `report.md`, so switched-off code is not mistaken for a working feature.

## Code in no flow

`report.md` lists code that nothing seems to run. It is dead code, or something the rules do not know, so check before you delete it. Not in that list, because it does run (`reached` in `code_index` says which it is):

- `OUTSIDE_FLOWS`: what a constructor, a constant or a static block calls, and what a library then calls on an object made there
- `LIBRARY_CALLBACK`: methods a library calls, because they implement its interface or have an annotation such as `@PrePersist` (`callback.annotations` in the rules file)

Pass the libraries with `--classpath`. Without them, capmap can only guess which methods a library calls.

## Business rules

`rules` in each flow file holds the checks that reject something: `if` conditions that throw or return, validation annotations, library guards such as `Assert.notNull` (`guard.calls` in the rules file), and calls to your own helpers that always throw, such as `Checks.fail("...")`. Generated code is left out.

## Confidence

- **CERTAIN**: the target is known
- **POSSIBLE**: several implementations could run, or a library is missing
- **UNRESOLVED**: something in the flow has an unknown target. Do not report a feature as missing based on this flow

## Rules

Framework knowledge is in `src/main/resources/spring.properties`. Copy it, edit it and pass it with `--rules` to support in-house annotations or clients.

## Not covered yet

- Spring XML, BPMN/Camunda, Struts, EJB, JAX-RS and Kotlin: detected and reported as warnings
- Aspects: the advice is a flow of its own, not linked to the methods it runs around
- Flows leave out stored procedure bodies (a story can quote them), reflection, and `@Profile`/conditional beans (all candidates are kept as POSSIBLE)
- Custom annotations built on top of `@GetMapping` and similar: add them to the rules file. Their path is read only from their own arguments
- Functional routes (`RouterFunction`)
- Lombok is recognised by name for getters, setters, builders and loggers
