# Where Memory fits

Memory is a long-term memory layer for JVM applications. Keep the conversation history in the
framework or session store that owns it; use Memory for governed records that can be recalled
across turns and sessions. The adapters connect those layers. A message log and a long-term
record have different lifecycles, even when the application persists both locally.

## The nearby choices

These are descriptions from the projects' documentation, not measured comparisons:

| Shape | Example | What it provides |
|---|---|---|
| Conversation context | [Spring AI Session](https://docs.spring.io/spring-ai/reference/memory/session/index.html) | An append-only conversation event log and views used to assemble the prompt. |
| Bounded chat memory | [LangChain4j chat memory](https://docs.langchain4j.dev/tutorials/chat-memory/) | Message or token windows with a replaceable store; the documentation distinguishes prompt memory from a complete history. |
| File notes managed by the agent | [Spring AI AutoMemoryTools](https://docs.spring.io/spring-ai/reference/agents/agent-utils.html) | Tools for reading and editing persistent memory files, with advisors and background consolidation. |
| Managed memory service | [Amazon Bedrock AgentCore Memory](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/memory-types.html), with its [Spring AI SDK](https://aws.amazon.com/blogs/machine-learning/spring-ai-sdk-for-amazon-bedrock-agentcore-is-now-generally-available/) | Conversation events and asynchronous long-term memory strategies, integrated through Spring advisors. |

Memory's own focus is explicit write authority, reviewable admission decisions, retained historical
readings and access-controlled retrieval. These contracts are visible through the
[REST API](rest-api.md), [journal](journal-format.md), [agent isolation](agent-isolation.md) and
[reviewable dreaming proposals](dreaming.md). Extraction and consolidation also exist in other
systems; their presence alone is not a quality comparison.

## Deployment boundary

The library runs in-process with local inference through Models and ModelJars. Applications can
use embedded persistence or an optional S3-compatible durable floor with a single writer.
The [storage guide](incremental-vector-storage.md) documents writer fencing and reader refresh.
Hosted model calls are explicit per-stage choices. Selecting them changes the data-egress and
cost properties of that deployment.

## What has been measured

The [generated evidence page](evidence.md) links committed result artifacts and records sample
counts, repeated runs, reader and judge identities, prompts, floors and build hashes where the
original runs captured them. Missing provenance is labelled as missing; it is not filled in after
the fact. The [README benchmark table](../README.md#benchmarks) is generated from those records.

For the conversational headline cells, inspect the
[LongMemEval record](../benchmark-results/2026-11-01-w1.2-longmemeval-judged/replicates.json),
[LoCoMo record](../benchmark-results/2026-11-01-w1.3-locomo-judged/replicates.json), and
[conflict-resolution record](../benchmark-results/2026-11-02-g11-mab-pin-oldest-first/replicates-rank.json).
They used hosted readers and predate an index-score correction; the
[index-impact record](../benchmark-results/2026-11-04-index-scale-impact/summary.json) and the generated
table state the limits of their reuse. They are not measurements of today's default local stack.

The `swe` profile is a designed configuration, **unmeasured for coding-task improvement**.
Its functional scenarios and token-budget checks do not establish better coding outcomes.
There is no qualified head-to-head claim here against the systems above, and no inherited
performance claim from their own leaderboards. Pending measurements remain tracked as issues.

## Maintaining this page

CI regenerates the evidence page and README table from committed artifacts and rejects new
hand-typed measurement lines in README and documentation prose. It also checks the public vocabulary across the
README, changelog and nested documentation, including code examples and comments. The vocabulary
policy is reviewed separately from the copy. Keep numeric results in their generated tables and
link the underlying experiment from any discussion of them.
