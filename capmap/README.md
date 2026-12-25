# capmap

Maps what a Java codebase does: every entry point, the code it runs, the business rules on the way, and where it ends (database, event, HTTP call, cache).

Phase 1 is the code index. It uses no AI, so the same code always gives the same result. Phase 2 adds capabilities: descriptions in business words, written by an AI assistant (GitHub Copilot or Claude Code), checked against the code by capmap and reviewed by a person. Phase 3 checks a story against both: what exists, what to extend and what was not found.

## Quick start, with Claude Code or GitHub Copilot

1. Build capmap (below), then install the skills once in the repository you want to describe. Both tools read this folder:

   ```
   mkdir -p /path/to/repo/.claude/skills
   cp -r skills/* /path/to/repo/.claude/skills/
   ```

2. Tell them where the jar is: `export CAPMAP_JAR=/path/to/capmap.jar`
3. Open the repository in the tool and ask it to run the `releaseinit` skill, for example "run releaseinit for the orders area". In Claude Code you can type `/releaseinit orders`. It collects the libraries, indexes the code and describes that area. A person reviews the result.
4. From then on, ask "check story.json against the code".

Commit `capabilities/`, with the baseline file in it. Run step 3 again for each release: it then works only on what changed, also in a fresh clone on another computer.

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
java -jar target/capmap.jar save capabilities/
java -jar target/capmap.jar match story.json
java -jar target/capmap.jar report checks/story.check.json
```

Results go to `capmap-out/`:

- `report.md`: all flows, unexplained code, unresolved calls
- `flows/*.json`: one file per flow with rules, exits and source, ready to give to Copilot or Claude Code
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

A capability file describes one feature and quotes the code that proves it. `skills/extract-capability` teaches an AI assistant to write one from a flow file, and `skills/check-story` to check a story. They are the same for GitHub Copilot and Claude Code, and both read this folder, so install them once (see Quick start).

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

Evidence can point to a method, `shop.OrderService#place(Order)`, or to a field with validation annotations, `shop.Order#amount`. Only that code is watched: a change in another method it calls does not make it stale.

## Check a story

```
capmap match story.json                      find candidates for each acceptance criterion
capmap report checks/story.check.json        check the verdicts and write the report
```

The `check-story` skill does the steps in between. They can also be done by hand:

1. `match` reads criteria that are already split. capmap does not split stories. `title` is optional, but its words help the search:

   ```json
   { "title": "Voucher rules", "criteria": [{ "id": "AC1", "text": "A shopper can claim a voucher." }] }
   ```

2. Choose code words for each criterion in `capmap-out/stories/<story>.words.json`, such as `{"AC1": ["coupon", "limit"]}`, and run `match` again. This step matters: on macrozheng/mall the right flow was in the top 5 for 7 of 18 criteria without code words, and 18 of 18 with them. The same person wrote the criteria and the words, so expect less on your own code.
3. Judge each criterion in `checks/<story>.check.json`. `skills/check-story/SKILL.md` has the format.
4. A person reads the report, opens the quoted code and fills in `review`. Then run `report` again.

| Verdict | Rule that `report` enforces |
|---|---|
| `Exists` | has evidence, and nothing is missing |
| `Extend` | has evidence, and says what is missing |
| `No evidence found` | was searched with code words, and has no evidence |
| `Can't tell` | says why |
| `New` | only in a person's `review` |

Evidence is checked as in `save`. If the code has changed, the criterion becomes `Can't tell` and `STALE`, even if a person had confirmed it. If the wording of a criterion changes, it must be judged again. `conflict` in a review marks a criterion that contradicts what the code does on purpose today.

capmap cannot tell who filled in `review`. Look at the Git history of the check file if that matters.

The story is not stored in `graph.db`, but the match file and the report in `capmap-out/stories/` contain the text of its criteria. Do not commit `capmap-out/`.

## Secrets

Secret values in Java code become `[MASKED]` before the code is read, so they do not reach the flow files, `report.md` or `graph.db`. What counts as a secret is set by the `secret.*` rules: variables, setters, keys and method parameters with names such as password, and known shapes such as JWTs, private keys and passwords in URLs.

This is a safety net, not a guarantee. A secret in a variable with an ordinary name, such as `x = "hunter2"` or `encoder.encode("hunter2")`, is not found. Check the first flow files of a new repository before sharing them. Because hashes are made after masking, changing only a secret's value does not make evidence stale.

## Entry points Spring never starts

A method with `@Scheduled`, `@GetMapping` and so on is a flow only if Spring creates its class: through an annotation such as `@Component`, a project annotation built on one, a `@Bean` method, or `@Import`. Others are listed in `report.md`, so switched-off code is not mistaken for a working feature.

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
- Aspects: detected, not applied to flows
- Stored procedure bodies, reflection, and `@Profile`/conditional beans (all candidates are kept as POSSIBLE)
- Custom annotations built on top of `@GetMapping` and similar: add them to the rules file. Their path is read only from their own arguments
- Functional routes (`RouterFunction`)
- Lombok is recognised by name for getters, setters, builders and loggers
