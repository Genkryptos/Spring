# capmap

Maps what a Java codebase does: every entry point, the code it runs, the business rules on the way, and where it ends (database, event, HTTP call, cache).

This is Phase 1: the code index. It uses no AI, so the same code always gives the same result.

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
```

Results go to `capmap-out/`:

- `report.md`: all flows, unexplained code, unresolved calls
- `flows/*.json`: one file per flow with rules, exits and source, ready to give to Copilot
- `graph.db`: SQLite with `code_index`, `code_edge`, `flow`, `flow_step`, `flow_exit`, `signal`, plus empty `capability` tables for Phase 2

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
