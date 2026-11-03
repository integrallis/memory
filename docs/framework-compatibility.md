# Framework compatibility

`memory-spring-ai` and `memory-langchain4j` are each one artifact across the framework lines below.
Their framework dependencies are `compileOnly`, so the application's own BOM chooses the framework
version at runtime; the adapters bring none of their own. The lines listed here are the ones a CI
matrix builds and tests on every pull request and every push to `main` (the `framework-compat`
job in `.github/workflows/ci.yml`). A line not listed is not claimed.

## Supported matrix

Versions were read from Maven Central's `maven-metadata.xml` for
`org.springframework.ai:spring-ai-client-chat` and `dev.langchain4j:langchain4j-core` on
2026-11-03. Each Spring Boot version is the one that Spring AI release's own published POMs
depend on (`spring-ai-client-chat` and `spring-ai-autoconfigure-model-chat-client`), not a guess.

| Adapter              | Framework line           | Version tested | Spring Boot | Local result, 2026-11-03     |
|----------------------|--------------------------|----------------|-------------|------------------------------|
| `memory-spring-ai`   | Spring AI 1.1.x          | 1.1.8          | 3.5.15      | pass, 28 tests               |
| `memory-spring-ai`   | Spring AI 2.0.x          | 2.0.2          | 4.1.2       | pass, 28 tests               |
| `memory-spring-ai`   | Spring AI 2.1 (pre-GA)   | 2.1.0-RC1      | 4.2.0-RC1   | pass, 28 tests (after #48's test fix) |
| `memory-langchain4j` | LangChain4j 1.6.x        | 1.6.0          | n/a         | pass, 22 tests (per-event capture) |
| `memory-langchain4j` | LangChain4j 1.17.x       | 1.17.2         | n/a         | pass, 22 tests (per-event capture) |
| `memory-langchain4j` | LangChain4j 1.23.x       | 1.23.0         | n/a         | pass, 33 tests (both capture modes) |

The build job additionally tests the `gradle.properties` baseline (Spring AI 2.0.0 with Spring Boot
4.1.0, LangChain4j 1.23.0).

Notes on the cells:

- **Spring AI 2.1 is a release candidate.** Maven Central carries `2.1.0-M1` and `2.1.0-RC1` and no
  GA as of 2026-11-03. The cell tests the RC; when 2.1.0 ships the cell moves to it.
- **Spring AI 2.1 deprecates `ChatMemory`.** `org.springframework.ai.chat.memory.ChatMemory` is
  `@Deprecated(since = "2.1.0", forRemoval = true)` in `spring-ai-model-2.1.0-RC1.jar` (read with
  `javap`). The adapter does not implement or use it, so production code compiled unchanged; one
  test referenced it as a class literal to assert the auto-configuration does not register one,
  and under `-Werror` that reference failed compilation on 2.1. The test now names the class
  instead, and the same assertion runs on every line.
- **LangChain4j 1.6.0 is the floor.** `ConversationCaptureListener` (#45) is built on the AI
  Service event API (`dev.langchain4j.observability.api.event`), which first ships in
  `langchain4j-core` 1.6.0: checked by listing the jar of the newest patch of every 1.x line on
  Maven Central (absent from 1.0.1 through 1.5.4, present from 1.6.0), so the lines before it cannot compile the adapter (seen on 1.0.1).
  The LangChain4j counts above were re-measured after #45 landed; they differ by line because the
  single-summary capture mode exists only from 1.23.0, and its variants are generated only there.
- **LangChain4j 0.x is not supported.** Its store and retriever interfaces differ; the policy is
  the one the vectors and models repositories follow.
- **Spring AI 1.0.x is not in the matrix.** The family policy supports 1.1.x and later; 1.0.x was
  not tested and is not claimed.

## Reproducing a cell

```bash
./gradlew :memory-spring-ai:test -PspringAiVersion=1.1.8 -PspringBootVersion=3.5.15
./gradlew :memory-langchain4j:test -Plangchain4jVersion=1.6.0
```

Spring Boot must move with Spring AI: pass both properties together, using the pairing in the table.

## How a cell proves what it tested

A version property that silently stopped reaching the build would make every cell test the
baseline and pass. So the effect is asserted, not the declaration: `verifyFrameworkVersions` (root
`build.gradle.kts`) runs before each adapter's test task, reads the resolved `compileClasspath` and
`testRuntimeClasspath`, prints `requested=… resolved=…` for every framework coordinate, writes them
to `<module>/build/framework-compat/resolved.txt`, and fails if any resolved version differs from
the requested one. The CI step then reads that file back into the job summary and checks the
expected line is present for both classpaths, and a cell that ran zero tests fails.

Checked against a deliberate break on 2026-11-03: adding a second `langchain4j-core:1.23.0` pin to
the test runtime and running with `-Plangchain4jVersion=1.17.2` failed with
`testRuntimeClasspath resolves dev.langchain4j:langchain4j-core to 1.23.0, not the requested 1.17.2`.

This repository does not use Gradle dependency locking, so the models repository's `--write-locks`
flag would do nothing here and is not passed.

## The published POM carries no framework groupId

`verifyPomFrameworkGroups` generates each published module's real POM (through a `maven-publish`
publication with no repository configured, so nothing is published by it) and fails `check` if any
`<dependency>` names a groupId of `org.springframework`, `org.springframework.*`, `dev.langchain4j`
or `dev.langchain4j.*`. It covers every module in `publishedModuleNames`, so a framework dependency
arriving through another published module is caught at that module's POM.
`verifyPomLeakCheckRejectsLeak` is the rule's negative test and also runs under `check`: the rule
must reject each of those groups in a synthetic POM and accept a clean one. Checked against a real
break on 2026-11-03 as well: changing `memory-spring-ai`'s `spring-ai-model` from `compileOnly` to
`implementation` failed the build with `memory-spring-ai's published POM declares
[org.springframework.ai]`.

There is no publish workflow in this repository yet. Both checks run in `./gradlew build`, which a
publish will run; wiring the compat matrix as a required gate of that workflow is part of the
release work (#49).
