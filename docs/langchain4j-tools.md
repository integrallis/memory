# Memory tools for LangChain4j

`MemoryToolProvider` adapts `MemoryToolSpec` entries from the shared `memory-mcp` catalog to
LangChain4j's `ToolProvider`. Register it with `AiServices.builder(...).toolProvider(provider)`.
Tool names, descriptions, parameter types and required fields come from the catalog. A host can
select a subset before constructing the provider, including `MemoryTools.READ_TOOLS` for a
read-only tool list. Use `MemoryTools.withoutReadWriteBack()` as well when reads must not update
access metadata.

Construct `MemoryTools` with the host's authenticated `ToolCallers`, then pass `catalog.specs()`
to `new MemoryToolProvider(...)`. The provider does not authenticate a model-supplied `userId`,
`agentId`, or LangChain4j chat memory id. The host must bind the permitted principal and partition
and reject any attempted widening. A fixed provider retains that binding across invocations;
multi-user applications should select a caller-bound provider from authenticated request context.
Never treat a model argument or conversation id as proof of authorization.

The adapter rejects malformed JSON, duplicate keys, trailing JSON values, undeclared fields,
missing required fields and wrong top-level parameter types before invoking a handler. Integer
parameters must fit a Java `int`; argument JSON is limited to 1,048,576 characters. Optional JSON
nulls are treated as absent, as on the MCP surface. Array contents retain the catalog's contract;
the adapter does not invent an element schema the catalog does not declare.

LangChain4j receives the catalog's answer as text, including actionable refusal explanations.
An unexpected exception from a host handler produces a generic failure answer. The provider
does not translate refusal text into success or claim that LangChain4j has MCP's `isError` flag.

The adapter now depends on `memory-mcp` for this shared catalog, bringing its facade and MCP SDK
runtime dependencies. LangChain4j itself remains `compileOnly`: the application owns its version.

## Quarkus smoke application

`integration-tests/quarkus` is a standalone Gradle application using the current checkout through
a composite build. It pins Quarkus 4.0.0 and Quarkus LangChain4j 2.0.0; that extension's BOM owns
LangChain4j 1.24.0. Run it from the repository root:

```sh
integration-tests/quarkus/gradlew -p integration-tests/quarkus test
```

The fixture has its own checksum-pinned Gradle 9.6.0 wrapper, required by Quarkus 4. The main
repository keeps its existing wrapper.

The test boots Quarkus and injects a generated `@RegisterAiService`, a caller-bound catalog
provider, and `MemoryChatMemoryStore`. It checks a tool write, refusal of another subject's write,
and separate conversation histories. A scripted `ChatModel` and a fixed embedder keep the smoke
test deterministic and independent of inference services or model downloads. It is a framework
integration test, not a retrieval-quality measurement.
