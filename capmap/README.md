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
java -jar target/capmap.jar flow 12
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
