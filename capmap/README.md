# capmap

Maps what a Java codebase does: every entry point, the code it runs, the business rules on the way, and where it ends (database, event, HTTP call, cache).

Phase 1 is the code index. It uses no AI, so the same code always gives the same result. Phase 2 adds capabilities: descriptions in business words, written by Copilot, checked against the code by capmap and reviewed by a person.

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
```

Results go to `capmap-out/`:

- `report.md`: all flows, unexplained code, unresolved calls
- `flows/*.json`: one file per flow with rules, exits and source, ready to give to Copilot
- `graph.db`: SQLite with `code_index`, `code_edge`, `flow`, `flow_step`, `flow_exit`, `signal`, and a copy of the saved capabilities

## Get accurate results

1. Build the target project first, so generated sources (OpenAPI, MapStruct) exist.
2. Collect its libraries and pass them. Without them capmap still runs, but marks some calls as possible or unresolved.

   ```
   mvn dependency:copy-dependencies -DoutputDirectory=/tmp/libs
   ```

3. Compare with the running app. Save `/actuator/mappings` to a file, then:

   ```
   java -jar target/capmap.jar verify mappings.json
   ```

   Any `MISSED` line is an endpoint capmap did not find.

## Flow ids

An id such as `7f50305a53` comes from the flow's kind, trigger and entry method, so it stays the same when other code is added, moved within a file, or given a new parameter. It changes if the trigger, class or method is renamed.

## Capabilities

A capability file describes one feature and quotes the code that proves it. `skills/extract-capability` teaches Copilot to write one from a flow file. Install it in the repository you are describing:

```
mkdir -p /path/to/repo/.github/skills
cp -r skills/extract-capability /path/to/repo/.github/skills/
```

Keep the files in Git, in `capabilities/`, in the same private repository as the code: they quote it. They are the source of truth; `graph.db` only holds a copy.

`capmap save <file>` checks a file and loads it. `capmap save <folder>` loads every `.json` file in the folder and removes capabilities whose file is gone, unless a file was rejected. The exit code is 1 if anything is rejected.

| Result | Meaning |
|---|---|
| `OK` | every quote is inside the method or field it names, and that code belongs to a listed flow |
| `STALE` | loaded, but the code has changed since. Not proof until it is extracted again |
| `REJECTED` | not loaded. The method, flow or quote does not exist, or the file is malformed |

`capmap index` checks loaded capabilities again and lists stale ones on screen and in `report.md`. Spacing is ignored, so moving or reformatting code does not make evidence stale, and `save` corrects the line number in its copy.

Evidence can point to a method, `shop.OrderService#place(Order)`, or to a field with validation annotations, `shop.Order#amount`. Only that code is watched: a change in another method it calls does not make it stale.

## Secrets

Secret values in Java code become `[MASKED]` before the code is read, so they do not reach the flow files, `report.md` or `graph.db`. What counts as a secret is set by the `secret.*` rules: variables, setters and keys with names such as password, and known shapes such as JWTs, private keys and passwords in URLs.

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
